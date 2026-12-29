using System.Buffers.Binary;
using System.Text;
using MediaSafe.Crypto;
using MediaSafe.Telegram;

namespace MediaSafe.Tests;

/// <summary>Код, по которому телефон подключается сам.</summary>
public sealed class LinkTests : LabTests
{
    private const string Hash = "0123456789abcdef0123456789abcdef";
    private static readonly PasswordCost Light = new(8 * 1024, 1, 1);

    /// <summary>То же самое делает телефон, только на другом языке.</summary>
    private static (byte[] Key, LinkInfo Info) Read(string text, string password)
    {
        var plain = PasswordSeal.Open(LinkCode.Mark, text, password) ?? throw new InvalidOperationException("Пароль не подошёл");
        var at = ArchiveKey.Size;
        var key = plain[..at];
        var id = BinaryPrimitives.ReadInt32BigEndian(plain.AsSpan(at));
        at += 4;
        var (hash, phone) = (Text(), Text());
        var groups = new List<LinkedGroup>();
        for (var left = plain[at++]; left > 0; left--)
        {
            var chat = BinaryPrimitives.ReadInt64BigEndian(plain.AsSpan(at));
            var channel = plain[at + 8] == 1;
            at += 9;
            groups.Add(new LinkedGroup(chat, Text(), channel));
        }
        Assert.Equal(plain.Length, at);
        return (key, new LinkInfo(id, hash, phone, groups));

        string Text()
        {
            var size = plain[at];
            at += 1 + size;
            return Encoding.UTF8.GetString(plain, at - size, size);
        }
    }

    [Fact]
    public void Everything_the_phone_needs_is_inside_and_hidden()
    {
        using var key = ArchiveKey.Create();
        var info = new LinkInfo(12345678, Hash, "79990000001", [new LinkedGroup(-1001234567890, "Мой архив", false), new LinkedGroup(-1009876543210, "Канал", true)]);
        var text = LinkCode.Wrap(key, info, "лиса и ёжик", Light);
        var (master, read) = Read(text, "лиса и ёжик");
        Assert.Equal(key.Expose(Convert.ToHexString), Convert.ToHexString(master));
        Assert.Equal((info.ApiId, info.ApiHash, info.Phone), (read.ApiId, read.ApiHash, read.Phone));
        Assert.Equal(info.Groups, read.Groups);
        Assert.Null(PasswordSeal.Open(LinkCode.Mark, text, "лиса и ежик"));
        // В самом коде не видно ни ключей, ни номера, ни названий.
        foreach (var secret in new[] { Hash, "79990000001", "Мой архив", "12345678", "1234567890" }) Assert.DoesNotContain(secret, text);
        // Ключ восстановления и код подключения друг за друга не сойдут.
        Assert.False(RecoveryKey.Looks(text));
        Assert.Null(PasswordSeal.Open("MSKEY1", text.Replace(LinkCode.Mark, "MSKEY1"), "лиса и ёжик"));
    }

    [Fact]
    public void Even_a_long_list_of_groups_stays_readable_for_a_camera()
    {
        using var key = ArchiveKey.Create();
        // Самые длинные названия, какие разрешает Telegram, из самых длинных букв.
        var groups = Enumerable.Range(1, 40).Select(i => new LinkedGroup(-1_000_000_000_000 - i, string.Concat(Enumerable.Repeat("🦊", 64)), false)).ToList();
        var text = LinkCode.Wrap(key, new LinkInfo(int.MaxValue, Hash, "7999000000100", groups), "пароль", Light);
        var read = Read(text, "пароль").Info;
        Assert.Equal(6, read.Groups.Count);
        Assert.All(read.Groups, group => Assert.Equal(string.Concat(Enumerable.Repeat("🦊", 16)), group.Title));
        Assert.True(text.Length < 900, $"{text.Length} знаков");
        // С одной группой клетки крупные.
        Assert.True(LinkCode.Wrap(key, new LinkInfo(12345678, Hash, "79990000001", [new LinkedGroup(-1001234567890, "Мой архив", false)]), "пароль").Length < 252);
    }

    [Fact]
    public async Task The_program_gives_the_code_only_for_the_password()
    {
        var (device, chat) = await NewArchive();
        device.Engine.Secrets.Update(known => known with { ApiId = 12345678, ApiHash = Hash });
        Assert.Null(await device.Engine.Link("не тот пароль"));
        var text = await device.Engine.Link(Device.Password);
        var (master, info) = Read(text!, Device.Password);
        Assert.Equal(device.Engine.Keys.Key!.Expose(Convert.ToHexString), Convert.ToHexString(master));
        Assert.Equal((12345678, Hash, "79990000001"), (info.ApiId, info.ApiHash, info.Phone));
        Assert.Equal([new LinkedGroup(chat.ChatId, chat.Title, false)], info.Groups);
        // Без входа в Telegram номера не узнать, но всё остальное в коде есть: номер спросит сам телефон.
        device.Td.Override = request => request.Type() == "getMe" ? """{"@type":"error","code":401,"message":"Unauthorized"}""" : null;
        Assert.Equal("", Read((await device.Engine.Link(Device.Password))!, Device.Password).Info.Phone);
    }
}
