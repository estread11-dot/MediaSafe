using System.Globalization;
using System.Security.Cryptography;

namespace MediaSafe.Vault;

/// <summary>
/// Имя файла в Telegram. Оно случайное и ничего не говорит о содержимом. По нему программа узнаёт свои файлы
/// среди чужих и понимает, дошёл ли файл, если связь оборвалась посреди ответа.
/// </summary>
/// <param name="Id">32 шестнадцатеричных знака.</param>
/// <param name="Part">Номер части оригинала. У карточки минус один.</param>
public readonly record struct DocName(string Id, int Part)
{
    private const int CardPart = -1;
    private const string CardKind = ".msc", DataKind = ".msd";

    public bool IsCard => Part == CardPart;

    /// <summary>Связанные данные шифрования: файл годится только на своём месте.</summary>
    /// <param name="parts">Сколько всего частей у оригинала.</param>
    public byte[] Bound(int parts = 1) => System.Text.Encoding.UTF8.GetBytes(IsCard
        ? $"mediasafe/v1/card/{Id}"
        : string.Create(CultureInfo.InvariantCulture, $"mediasafe/v1/content/{Id}/{Part}/{parts}"));

    public static string NewId() => Convert.ToHexStringLower(RandomNumberGenerator.GetBytes(16));

    public static DocName Card(string id) => new(id, CardPart);
    public static DocName Data(string id, int part) => new(id, part);

    /// <summary>Null, если файл положил в группу кто-то другой.</summary>
    public static DocName? Parse(string name)
    {
        if (name.Length == 32 + CardKind.Length && name.EndsWith(CardKind, StringComparison.Ordinal) && IsId(name.AsSpan(0, 32))) return Card(name[..32]);
        if (name.Length < 34 + DataKind.Length || !name.EndsWith(DataKind, StringComparison.Ordinal) || name[32] != '-' || !IsId(name.AsSpan(0, 32))) return null;
        return int.TryParse(name.AsSpan(33, name.Length - 33 - DataKind.Length), NumberStyles.None, CultureInfo.InvariantCulture, out var part) && part < 10_000 && Data(name[..32], part) is var data && data.ToString() == name ? data : null;
    }

    private static bool IsId(ReadOnlySpan<char> text) => text.IndexOfAnyExcept("0123456789abcdef") < 0;

    public override string ToString() => IsCard ? Id + CardKind : string.Create(CultureInfo.InvariantCulture, $"{Id}-{Part}{DataKind}");
}
