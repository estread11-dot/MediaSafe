using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using MediaSafe.Crypto;
using MediaSafe.Storage;
using MediaSafe.Vault;

namespace MediaSafe.Tests;

public sealed class VaultTests : IDisposable
{
    private readonly string folder = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), "safe-" + Guid.NewGuid().ToString("n")[..8])).FullName;
    private readonly byte[] key = RandomNumberGenerator.GetBytes(32);

    public void Dispose() => Directory.Delete(folder, recursive: true);

    private static ItemCard Fox(string? id = null) => new()
    {
        Id = id ?? DocName.NewId(), At = DateTimeOffset.UtcNow, Name = "Лиса у реки.mp4", Type = ItemType.Video, Mime = "video/mp4", Size = 5_000_000_000, Parts = 3,
        Created = new DateTimeOffset(2026, 12, 26, 18, 44, 0, TimeSpan.Zero), Comment = "у старого моста", Width = 1920, Height = 1080, Seconds = 18.5, Print = "ab",
    };

    private static ArchiveKey Key() => ArchiveKey.Create();

    [Theory]
    [InlineData("00112233445566778899aabbccddeeff.msc", true, -1)]
    [InlineData("00112233445566778899aabbccddeeff-0.msd", false, 0)]
    [InlineData("00112233445566778899aabbccddeeff-12.msd", false, 12)]
    public void Own_files_are_recognized_by_name(string name, bool card, int part)
    {
        var parsed = DocName.Parse(name)!.Value;
        Assert.Equal((card, part, name), (parsed.IsCard, parsed.Part, parsed.ToString()));
    }

    [Theory]
    [InlineData("отпуск.jpg")]
    [InlineData("00112233445566778899AABBCCDDEEFF.msc")]
    [InlineData("00112233445566778899aabbccddeef.msc")]
    [InlineData("00112233445566778899aabbccddeeff-.msd")]
    [InlineData("00112233445566778899aabbccddeeff-01.msd")]
    [InlineData("00112233445566778899aabbccddeeff--1.msd")]
    [InlineData("00112233445566778899aabbccddeeff-99999.msd")]
    [InlineData("..\\..\\aabbccddeeff00112233445566.msc")]
    [InlineData("")]
    public void Foreign_files_are_left_alone(string name) => Assert.Null(DocName.Parse(name));

    [Fact]
    public void A_card_keeps_everything_and_shows_nothing()
    {
        var (card, thumb, name) = (Fox(), RandomNumberGenerator.GetBytes(20_000), DocName.Card(DocName.NewId()));
        var data = CardFile.Pack(card, thumb, name, key);
        Assert.Equal(0, (Opener.Open(data, key, name.Bound()).Length) % CardFile.Block);
        foreach (var secret in new[] { "Лиса", "мост", "video", "item" }) Assert.DoesNotContain(Encoding.Latin1.GetString(Encoding.UTF8.GetBytes(secret)), Encoding.Latin1.GetString(data));
        var (again, picture) = CardFile.Unpack(data, name, key)!.Value;
        Assert.Equal(card with { Thumb = thumb.Length }, again);
        Assert.Equal(thumb, picture);
    }

    [Fact]
    public void The_size_of_a_card_does_not_tell_about_the_comment()
    {
        var name = DocName.Card(DocName.NewId());
        Assert.Equal(CardFile.Pack(Fox() with { Comment = "" }, [], name, key).Length, CardFile.Pack(Fox() with { Comment = new string('ы', 3000) }, [], name, key).Length);
    }

    [Fact]
    public void A_card_moved_to_another_place_or_spoiled_is_refused()
    {
        var name = DocName.Card(DocName.NewId());
        var data = CardFile.Pack(Fox(), [1, 2, 3], name, key);
        Assert.Throws<SealBrokenException>(() => CardFile.Unpack(data, DocName.Card(DocName.NewId()), key));
        Assert.Throws<SealBrokenException>(() => CardFile.Unpack(data, name, RandomNumberGenerator.GetBytes(32)));
        data[^5] ^= 1;
        Assert.Throws<SealBrokenException>(() => CardFile.Unpack(data, name, key));
        Assert.Throws<SealBrokenException>(() => CardFile.Unpack(new byte[CardFile.Largest + 1], name, key));
    }

    [Fact]
    public void Unknown_fields_survive_an_edit_and_unknown_cards_are_skipped()
    {
        var name = DocName.Card(DocName.NewId());
        byte[] Sealed(string json)
        {
            var text = Encoding.UTF8.GetBytes(json);
            var plain = new byte[CardFile.Block];
            System.Buffers.Binary.BinaryPrimitives.WriteInt32BigEndian(plain, text.Length);
            text.CopyTo(plain, 4);
            return Sealer.Seal(plain, key, name.Bound());
        }

        var future = (ItemCard)CardFile.Unpack(Sealed("""{"kind":"item","id":"1","rev":1,"name":"a","type":"photo","stars":5,"place":{"x":1}}"""), name, key)!.Value.Card;
        var edited = (ItemCard)CardFile.Unpack(CardFile.Pack(future with { Name = "b", Rev = 2 }, [], name, key), name, key)!.Value.Card;
        Assert.Equal(("b", 2, 5), (edited.Name, edited.Rev, edited.Other!["stars"].GetInt32()));
        Assert.Null(CardFile.Unpack(Sealed("""{"kind":"album","id":"1"}"""), name, key));
        Assert.Null(CardFile.Unpack(Sealed("""{"kind":"item","id":"1"}"""), name, key));
        Assert.Null(CardFile.Unpack(Sealed("не запись"), name, key));
    }

    [Fact]
    public void The_later_edit_wins_no_matter_which_comes_first()
    {
        var first = Fox();
        var second = first with { Rev = 2, Name = "Лиса.mp4", At = first.At.AddMinutes(-5) };
        var rival = second with { Name = "Лис.mp4", At = first.At.AddMinutes(1) };
        var empty = new Archive { ChatId = -1, Title = "" };
        string Winner(params (ItemCard Card, string File)[] cards) => cards.Aggregate(empty, (archive, item) => archive.With(item.Card, item.File)).Items[first.Id].Card.Name;
        Assert.Equal("Лис.mp4", Winner((first, "a"), (second, "b"), (rival, "c")));
        Assert.Equal("Лис.mp4", Winner((rival, "c"), (second, "b"), (first, "a")));
        Assert.Equal("Лиса.mp4", Winner((second, "b"), (second with { Name = "Другая" }, "a")));
    }

    [Fact]
    public void Items_of_a_removed_category_stay_without_one()
    {
        var category = new CategoryCard { Id = "к", Name = "Лисы" };
        var item = Fox() with { Category = "к" };
        var archive = new Archive { ChatId = -1, Title = "" }.With(item, "1").With(category, "2");
        Assert.Equal("к", archive.CategoryOf(item));
        archive = archive.With(category with { Rev = 2, Gone = true }, "3");
        Assert.Equal("", archive.CategoryOf(item));
        Assert.Empty(archive.LiveCategories);
        Assert.False(archive.HasOriginal(item));
        archive = archive with { Files = archive.Files.AddRange(Enumerable.Range(0, 3).Select(part => KeyValuePair.Create(DocName.Data(item.Id, part).ToString(), 1L))) };
        Assert.True(archive.HasOriginal(item));
    }

    [Fact]
    public void Catalog_is_sealed_on_the_disk_and_empty_when_closed()
    {
        using var archive = Key();
        var path = Path.Combine(folder, "catalog.bin");
        var catalog = new Catalog(path);
        catalog.Open(archive);
        catalog.Add(new Archive { ChatId = -100, Title = "Тайная группа" });
        catalog.Add(new Archive { ChatId = -200, Title = "Вторая" });
        catalog.Change(-100, item => item.With(Fox(), "карточка") with { Newest = 7, Files = item.Files.Add("имя", 5) });
        catalog.Close();
        Assert.Empty(catalog.All);
        Assert.DoesNotContain("Тайная", Encoding.UTF8.GetString(File.ReadAllBytes(path)));

        var again = new Catalog(path);
        again.Open(archive);
        Assert.Equal(["Тайная группа", "Вторая"], again.All.Select(item => item.Title));
        Assert.Equal((7, 5, "Лиса у реки.mp4"), (again.All[0].Newest, again.All[0].Files["имя"], again.All[0].Items.Values.Single().Card.Name));

        using var other = Key();
        var foreign = new Catalog(path);
        foreign.Open(other);
        Assert.Empty(foreign.All);
    }

    private sealed class Plain : ICipher
    {
        public byte[] Protect(byte[] data) => [.. data.Reverse()];
        public byte[]? Unprotect(byte[] data) => [.. data.Reverse()];
    }

    [Fact]
    public void The_lock_opens_only_with_the_password()
    {
        var path = Path.Combine(folder, "key.bin");
        var cost = new PasswordCost(8 * 1024, 1, 1);
        var store = new KeyStore(path, new Plain(), cost);
        Assert.Equal(LockState.Empty, store.State);
        store.Create("правильный пароль");
        var content = store.Key!.For(KeyPurpose.Content);
        Assert.Throws<InvalidOperationException>(() => store.Create("ещё один"));
        store.Lock();
        Assert.Equal((LockState.Locked, null), (store.State, store.Key));

        var again = new KeyStore(path, new Plain(), cost);
        Assert.Equal(LockState.Locked, again.State);
        Assert.False(again.Unlock("неправильный"));
        Assert.True(again.Unlock("правильный пароль"));
        Assert.Equal(content, again.Key!.For(KeyPurpose.Content));

        Assert.False(again.ChangePassword("неправильный", "новый пароль"));
        Assert.True(again.ChangePassword("правильный пароль", "новый пароль"));
        again.Lock();
        Assert.False(again.Unlock("правильный пароль"));
        Assert.True(again.Unlock("новый пароль"));
        Assert.Equal(content, again.Key!.For(KeyPurpose.Content));
    }

    [Fact]
    public void Another_device_gets_the_same_archive_by_the_recovery_key()
    {
        var cost = new PasswordCost(8 * 1024, 1, 1);
        var here = new KeyStore(Path.Combine(folder, "here.bin"), new Plain(), cost);
        here.Create("пароль этого компьютера");
        var text = here.Export("пароль для переноса");
        var there = new KeyStore(Path.Combine(folder, "there.bin"), new Plain(), cost);
        Assert.False(there.Import(text, "не тот", "пароль телефона"));
        Assert.Equal(LockState.Empty, there.State);
        Assert.True(there.Import(text, "пароль для переноса", "пароль телефона"));
        Assert.Equal(here.Key!.For(KeyPurpose.Card), there.Key!.For(KeyPurpose.Card));
        there.Lock();
        Assert.True(there.Unlock("пароль телефона"));
    }
}
