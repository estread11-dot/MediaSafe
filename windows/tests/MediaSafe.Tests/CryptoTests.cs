using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using MediaSafe.Crypto;

namespace MediaSafe.Tests;

public class CryptoTests
{
    private static readonly byte[] Bound = Encoding.UTF8.GetBytes("mediasafe/v1/content/00112233445566778899aabbccddeeff/0/1");
    private static readonly PasswordCost Light = new(8 * 1024, 1, 1);

    private static ArchiveKey Known() => new([.. Enumerable.Range(0, 32).Select(i => (byte)i)]);
    private static byte[] Pattern(int size) => [.. Enumerable.Range(0, size).Select(i => (byte)(i * 31 + (i >> 8)))];
    private static byte[] Sample(string name) => File.ReadAllBytes(Path.Combine(AppContext.BaseDirectory, "vectors", name));

    private sealed class Pieces(byte[] data) : ISegmentSource
    {
        public List<int> Asked { get; } = [];
        public long Length => data.Length;

        public ReadOnlyMemory<byte> Read(int segment, CancellationToken stop)
        {
            Asked.Add(segment);
            var start = segment * SealedFormat.Segment;
            return data.AsMemory(start, Math.Min(SealedFormat.Segment, data.Length - start));
        }

        public bool Discard(int segment) => false;
    }

    [Fact]
    public void Working_keys_are_the_same_as_on_the_phone()
    {
        using var key = Known();
        foreach (var item in JsonDocument.Parse(Sample("keys.json")).RootElement.EnumerateArray())
            Assert.Equal(item.GetProperty("key").GetString(), Convert.ToHexStringLower(key.For(Enum.Parse<KeyPurpose>(item.GetProperty("purpose").GetString()!, ignoreCase: true))));
    }

    [Theory]
    [InlineData(0)]
    [InlineData(11)]
    [InlineData(1048520)]
    [InlineData(1048521)]
    public void Files_sealed_by_tink_are_opened(int size)
    {
        using var key = Known();
        var data = Sample($"tink-{size}.msd");
        Assert.Equal(data.Length, SealedFormat.SealedLength(size));
        Assert.Equal(size, SealedFormat.PlainLength(data.Length));
        Assert.Equal(Pattern(size), Opener.Open(data, key.For(KeyPurpose.Content), Bound));
    }

    [Theory]
    [InlineData(0)]
    [InlineData(1)]
    [InlineData(1048519)]
    [InlineData(1048520)]
    [InlineData(1048521)]
    [InlineData(1048520 + 1048560)]
    [InlineData(1048520 + 1048560 + 1)]
    [InlineData(5_000_000)]
    public void Everything_sealed_opens_again(int size)
    {
        var key = RandomNumberGenerator.GetBytes(32);
        var data = Sealer.Seal(Pattern(size), key, Bound);
        Assert.Equal(SealedFormat.SealedLength(size), data.Length);
        Assert.Equal(Pattern(size), Opener.Open(data, key, Bound));
    }

    [Fact]
    public void Recovery_key_from_the_phone_is_opened()
    {
        using var key = RecoveryKey.Unwrap(Encoding.UTF8.GetString(Sample("android.mskey")), "лиса и ёжик");
        Assert.Equal(Known().For(KeyPurpose.Content), key!.For(KeyPurpose.Content));
    }

    [Fact]
    public void Link_code_from_the_phone_is_the_same()
    {
        var plain = PasswordSeal.Open(LinkCode.Mark, Encoding.UTF8.GetString(Sample("android.mslink")), "лиса и ёжик");
        var ours = PasswordSeal.Open(LinkCode.Mark, Encoding.UTF8.GetString(Sample("windows.mslink")), "лиса и ёжик");
        Assert.Equal(Known().Expose(master => master.ToArray()), plain![..ArchiveKey.Size]);
        Assert.Equal(ours, plain);
    }

    /// <summary>Образцы для проверки на телефоне. Записываются, только если попросили: переменная WRITE_VECTORS с папкой.</summary>
    [Fact]
    public void Samples_for_the_phone()
    {
        if (Environment.GetEnvironmentVariable("WRITE_VECTORS") is not { Length: > 0 } folder) return;
        foreach (var size in new[] { 0, 11, 1048520, 1048521 }) File.WriteAllBytes(Path.Combine(folder, $"windows-{size}.msd"), Sealer.Seal(Pattern(size), Known().For(KeyPurpose.Content), Bound));
        File.WriteAllText(Path.Combine(folder, "windows.mskey"), RecoveryKey.Wrap(Known(), "лиса и ёжик", new PasswordCost(8 * 1024, 2, 2)));
        var link = new LinkInfo(12345678, "0123456789abcdef0123456789abcdef", "79990000001", [new LinkedGroup(-1001234567890, "Мой архив 🦊", false), new LinkedGroup(-1009876543210, "Канал", true)]);
        File.WriteAllText(Path.Combine(folder, "windows.mslink"), LinkCode.Wrap(Known(), link, "лиса и ёжик", new PasswordCost(8 * 1024, 2, 2)));
    }

    [Fact]
    public void The_same_file_never_looks_the_same_twice()
    {
        var key = RandomNumberGenerator.GetBytes(32);
        var (one, two) = (Sealer.Seal(Pattern(500), key, Bound), Sealer.Seal(Pattern(500), key, Bound));
        Assert.NotEqual(one[..SealedFormat.Header], two[..SealedFormat.Header]);
        Assert.NotEqual(one[SealedFormat.Header..], two[SealedFormat.Header..]);
        Assert.DoesNotContain(Encoding.Latin1.GetString(Pattern(16)), Encoding.Latin1.GetString(one));
    }

    [Fact]
    public void Nothing_is_shown_when_anything_is_wrong()
    {
        var key = RandomNumberGenerator.GetBytes(32);
        var data = Sealer.Seal(Pattern(2_500_000), key, Bound);
        void Refused(byte[] spoiled, byte[]? otherKey = null, byte[]? otherBound = null) => Assert.Throws<SealBrokenException>(() => Opener.Open(spoiled, otherKey ?? key, otherBound ?? Bound));

        Refused(data, otherKey: RandomNumberGenerator.GetBytes(32));
        Refused(data, otherBound: "mediasafe/v1/content/00112233445566778899aabbccddeeff/1/2"u8.ToArray());
        foreach (var place in new[] { 0, 1, 20, 35, 40, 500_000, SealedFormat.Segment, data.Length - 1 })
        {
            var spoiled = data.ToArray();
            spoiled[place] ^= 1;
            Refused(spoiled);
        }
        // Обрезали по границе куска: оставшиеся куски целы, но видно, что последнего нет.
        Refused(data[..SealedFormat.Segment]);
        Refused(data[..(2 * SealedFormat.Segment)]);
        Refused(data[..^1]);
        Refused([.. data, 0]);
        // Куски поменяли местами.
        var swapped = data.ToArray();
        data.AsSpan(SealedFormat.Segment, 1000).CopyTo(swapped);
        Refused(swapped);
        Refused([]);
        Refused(data[..30]);
    }

    [Fact]
    public void A_big_file_is_read_from_any_place_and_only_where_needed()
    {
        var key = RandomNumberGenerator.GetBytes(32);
        var plain = Pattern(9_000_000);
        // Оригинал из двух частей: вторая начинается там, где кончилась первая.
        byte[] BoundOf(int part) => Encoding.UTF8.GetBytes($"часть {part} из 2");
        var parts = new[] { new Pieces(Sealer.Seal(plain.AsSpan(0, 5_000_000), key, BoundOf(0))), new Pieces(Sealer.Seal(plain.AsSpan(5_000_000), key, BoundOf(1))) };
        using var reader = new SealedReader(parts, key, BoundOf);
        Assert.Equal(plain.Length, reader.Length);

        var buffer = new byte[300_000];
        reader.Position = 8_600_000;
        reader.ReadExactly(buffer);
        Assert.Equal(plain[8_600_000..8_900_000], buffer);
        Assert.True(parts[0].Asked.Count == 0 && parts[1].Asked.Distinct().Count() == 2, "прочитано лишнее");

        reader.Position = 4_900_000;
        reader.ReadExactly(buffer);
        Assert.Equal(plain[4_900_000..5_200_000], buffer);
        reader.Position = 0;
        var whole = new MemoryStream();
        reader.CopyTo(whole);
        Assert.Equal(plain, whole.ToArray());
        Assert.Equal(0, reader.Read(buffer));
    }

    [Fact]
    public void A_spoiled_piece_stops_the_reading_but_not_the_rest_of_the_file()
    {
        var key = RandomNumberGenerator.GetBytes(32);
        var data = Sealer.Seal(Pattern(4_000_000), key, Bound);
        data[2 * SealedFormat.Segment + 7] ^= 1;
        using var reader = new SealedReader([new Pieces(data)], key, _ => Bound);
        reader.Position = 2 * SealedFormat.Segment;
        Assert.Throws<SealBrokenException>(() => reader.ReadByte());
        reader.Position = 10;
        Assert.Equal(Pattern(11)[10], reader.ReadByte());
    }

    [Fact]
    public void Recovery_key_opens_the_archive_only_with_the_password()
    {
        using var key = ArchiveKey.Create();
        var text = RecoveryKey.Wrap(key, "лиса и ёжик", Light);
        Assert.StartsWith("MSKEY1.", text);
        Assert.True(RecoveryKey.Looks(text));
        using var again = RecoveryKey.Unwrap($"  {text}\r\n", "лиса и ёжик");
        Assert.Equal(key.For(KeyPurpose.Content), again!.For(KeyPurpose.Content));
        Assert.Null(RecoveryKey.Unwrap(text, "лиса и ежик"));
        Assert.Null(RecoveryKey.Unwrap(text, ""));
        Assert.DoesNotContain(key.Expose(master => System.Buffers.Text.Base64Url.EncodeToString(master)), text);
    }

    [Fact]
    public void The_same_letters_typed_differently_are_the_same_password()
    {
        using var key = ArchiveKey.Create();
        // «й» одним знаком и «и» с отдельной чёрточкой: на телефоне и компьютере набирается по-разному.
        var text = RecoveryKey.Wrap(key, "\u0439", Light);
        Assert.NotNull(RecoveryKey.Unwrap(text, "\u0438\u0306"));
    }

    [Fact]
    public void A_changed_recovery_key_is_refused()
    {
        using var key = ArchiveKey.Create();
        var text = RecoveryKey.Wrap(key, "пароль", Light);
        var fields = text.Split('.');
        string With(int at, string value) => string.Join('.', fields.Select((field, i) => i == at ? value : field));
        Assert.Null(RecoveryKey.Unwrap(With(3, "2"), "пароль"));
        // Ослабить или сделать непосильной защиту подменой чисел нельзя.
        Assert.False(RecoveryKey.Looks(With(2, "8")));
        Assert.False(RecoveryKey.Looks(With(2, "99999999")));
        Assert.False(RecoveryKey.Looks(With(3, "0")));
        Assert.False(RecoveryKey.Looks(With(0, "MSKEY2")));
        Assert.False(RecoveryKey.Looks(With(6, "короткий")));
        Assert.False(RecoveryKey.Looks("просто текст"));
        Assert.False(RecoveryKey.Looks(""));
    }

    [Fact]
    public void An_erased_key_cannot_be_used()
    {
        var key = ArchiveKey.Create();
        Assert.Equal("Ключ архива", key.ToString());
        key.Dispose();
        Assert.Throws<ObjectDisposedException>(() => key.For(KeyPurpose.Card));
        Assert.Throws<ArgumentException>(() => new ArchiveKey(new byte[16]));
    }
}
