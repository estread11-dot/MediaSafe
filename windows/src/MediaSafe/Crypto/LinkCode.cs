using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text;

namespace MediaSafe.Crypto;

/// <summary>Группа, которую телефон подключит сам.</summary>
public sealed record LinkedGroup(long Id, string Title, bool IsChannel);

/// <summary>Что нужно телефону, чтобы войти в Telegram и найти архив.</summary>
public sealed record LinkInfo(int ApiId, string ApiHash, string Phone, IReadOnlyList<LinkedGroup> Groups);

/// <summary>
/// Код, по которому телефон подключается сам: ключ архива, api_id и api_hash, номер и группы. Всё это завёрнуто паролем
/// архива. Через интернет код не идёт: телефон читает его камерой прямо с экрана.
/// </summary>
public static class LinkCode
{
    public const string Mark = "MSLINK1";

    /// <summary>Чем больше записано, тем мельче клетки и тем труднее камере. Остальные группы на телефоне добавляют из списка.</summary>
    private const int MostGroups = 6;

    /// <summary>Настоящее название телефон узнает у Telegram. Это видно, только пока связи нет.</summary>
    private const int LongestTitle = 32;

    public static string Wrap(ArchiveKey key, LinkInfo info, string password, PasswordCost? cost = null)
    {
        // Массив закреплён и размера не меняет, поэтому стереть его можно целиком.
        var plain = GC.AllocateArray<byte>(2048, pinned: true);
        var at = 0;
        try
        {
            at += key.Expose(master =>
            {
                master.CopyTo(plain, at);
                return master.Length;
            });
            BinaryPrimitives.WriteInt32BigEndian(plain.AsSpan(at), info.ApiId);
            at += sizeof(int);
            Put(info.ApiHash);
            Put(info.Phone);
            plain[at++] = (byte)Math.Min(info.Groups.Count, MostGroups);
            foreach (var group in info.Groups.Take(MostGroups))
            {
                BinaryPrimitives.WriteInt64BigEndian(plain.AsSpan(at), group.Id);
                at += sizeof(long);
                plain[at++] = group.IsChannel ? (byte)1 : (byte)0;
                Put(group.Title.Length > LongestTitle ? group.Title[..LongestTitle] : group.Title);
            }
            return PasswordSeal.Seal(Mark, plain.AsSpan(0, at), password, cost ?? PasswordCost.Usual);
        }
        finally
        {
            CryptographicOperations.ZeroMemory(plain);
        }

        void Put(string text)
        {
            var size = Encoding.UTF8.GetBytes(text, plain.AsSpan(at + 1));
            plain[at] = checked((byte)size);
            at += 1 + size;
        }
    }
}
