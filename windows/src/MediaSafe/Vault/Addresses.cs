using System.Text.RegularExpressions;

namespace MediaSafe.Vault;

/// <summary>Адрес сайта внутри текста.</summary>
/// <param name="Start">Где начинается.</param>
/// <param name="Length">Сколько букв занимает.</param>
/// <param name="Url">Что открывать в браузере.</param>
public readonly record struct Address(int Start, int Length, string Url)
{
    /// <summary>Сайт без www.</summary>
    public string Host => Uri.TryCreate(Url, UriKind.Absolute, out var uri) ? uri.IdnHost is var host && host.StartsWith("www.") ? uri.Host[4..] : uri.Host : Url;
}

/// <summary>Находит в тексте ссылки. Как и Telegram, узнаёт и такие, у которых нет «https://» в начале: vk.com/example.</summary>
public static partial class Addresses
{
    private const string Endings = "com|ru|рф|su|org|net|info|me|io|be|tv|ua|by|kz|cc|gg|ai|co|uk|de|fr|eu|dev|app|online|site|store|shop|club|pro|xyz|link|news|media|video|cloud";

    public static IReadOnlyList<Address> In(string text)
    {
        // В большинстве подписей точки посреди слова нет, и искать там нечего.
        if (!text.Contains('.')) return [];
        var found = new List<Address>();
        foreach (Match match in Shape().Matches(text))
        {
            var length = Trim(match.ValueSpan);
            var url = match.Value[..length];
            if (!url.StartsWith("http://", StringComparison.OrdinalIgnoreCase) && !url.StartsWith("https://", StringComparison.OrdinalIgnoreCase)) url = "https://" + url;
            if (Uri.TryCreate(url, UriKind.Absolute, out var uri) && uri.Host.Contains('.')) found.Add(new Address(match.Index, length, url));
        }
        return found;
    }

    /// <summary>Точка и скобка в конце относятся к предложению, а не к ссылке. Но скобка бывает и частью адреса, если открылась в нём же.</summary>
    private static int Trim(ReadOnlySpan<char> address)
    {
        var length = address.Length;
        while (length > 0 && (".,;:!?'\"»…".Contains(address[length - 1]) || address[length - 1] == ')' && address[..length].Count('(') < address[..length].Count(')'))) length--;
        return length;
    }

    // Перед адресом не должно быть буквы или @: почта и хвост слова ссылками не считаются.
    [GeneratedRegex(@"(?<![\w@.\-/])(?:https?://[^\s<>«»""]+|(?:[\p{L}\d](?:[\p{L}\d-]*[\p{L}\d])?\.)+(?:" + Endings + @")(?![\p{L}\d@-])(?:[/?#][^\s<>«»""]*)?)", RegexOptions.IgnoreCase)]
    private static partial Regex Shape();
}
