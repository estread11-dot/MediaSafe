using System.Text.RegularExpressions;
using MediaSafe.Crypto;
using MediaSafe.Media;
using MediaSafe.Telegram;

namespace MediaSafe.Ui;

/// <summary>Объяснения простыми словами вместо кодов Telegram и Windows.</summary>
public static partial class Messages
{
    public const int HashLength = 32;

    public const string SelfDeleting = "AUTO_DELETE_IS_ON";

    public const string Offline = "Нет связи с Telegram. Проверьте интернет. Если Telegram у вас работает только через VPN, включите VPN.";

    /// <summary>Так путают при наборе вручную. В api_hash бывают только цифры и буквы от a до f, поэтому замена однозначна.</summary>
    private static readonly Dictionary<char, char> Lookalikes = new()
    {
        ['а'] = 'a', ['с'] = 'c', ['е'] = 'e', ['о'] = '0', ['o'] = '0', ['l'] = '1', ['i'] = '1',
    };

    /// <summary>Любая беда одной фразой.</summary>
    public static string Of(Exception error) => error switch
    {
        TdError refusal => General(refusal),
        SealBrokenException => "Файл повреждён или зашифрован другим ключом. Показать его нельзя.",
        PhotoUnreadableException => "Windows не умеет открывать такую картинку. Сохраните её копию и откройте в другой программе.",
        FileNotFoundException or DirectoryNotFoundException => "Файла нет на месте.",
        Work.NoRoomException => "На диске не хватает места, чтобы его зашифровать.",
        Work.DiskAwayException => "Диск, на который оно записывалось, не подключён.",
        UnauthorizedAccessException => "Windows не пускает к этому файлу.",
        IOException when (error.HResult & 0xFFFF) is 32 or 33 => "Файл занят другой программой.",
        IOException when (error.HResult & 0xFFFF) is 39 or 112 => "На диске закончилось место.",
        _ => $"Не получилось: {error.Message}",
    };

    /// <summary>Отказ во время входа в аккаунт.</summary>
    public static string SignIn(TdError error)
    {
        var text = error.Message;
        bool Has(string mark) => text.Contains(mark, StringComparison.OrdinalIgnoreCase);
        return error switch
        {
            _ when Has("API_ID_INVALID") || Has("api_id") => "api_id или api_hash не подходят. Сверьте их с my.telegram.org.",
            _ when Has("API_ID_PUBLISHED_FLOOD") => "Telegram ограничил вход с этими ключами. Проверьте, что api_id и api_hash ваши собственные.",
            _ when Has("PHONE_NUMBER_INVALID") => "Номер не подходит. Напишите его целиком, с плюсом и кодом страны.",
            _ when Has("PHONE_NUMBER_BANNED") => "Этот номер заблокирован в Telegram.",
            _ when Has("PHONE_CODE_EXPIRED") => "Код устарел. Запросите новый.",
            _ when Has("PASSWORD_HASH_INVALID") => "Пароль не подошёл.",
            _ when Has("CODE_INVALID") || Has("CODE_EMPTY") => "Код не подошёл. Проверьте цифры.",
            _ when Has("already in use") => "Программа уже запущена.",
            _ when Has("disk space") || Has("no space") => "На диске закончилось место. Освободите его и попробуйте снова.",
            _ when Has("UPDATE_APP_TO_LOGIN") => "Telegram требует более новую версию программы.",
            _ => General(error),
        };
    }

    /// <summary>Отказ при работе с группами и файлами.</summary>
    public static string General(TdError error) => Of(Refusal.Of(error));

    public static string Of(Refusal refusal) => refusal.Reason switch
    {
        RefusalReason.Busy => $"Слишком много запросов. Telegram просит подождать {Words.Wait(refusal.RetryAfter == default ? TimeSpan.FromMinutes(1) : refusal.RetryAfter)}.",
        RefusalReason.Network => Offline,
        RefusalReason.SignedOut => "Вход в Telegram завершён. Войдите ещё раз.",
        _ when refusal.Text.Contains("CHANNELS_TOO_MUCH", StringComparison.OrdinalIgnoreCase) => "У вас слишком много групп и каналов. Выйдите из ненужных в Telegram и попробуйте снова.",
        _ when refusal.Text == "Not Found" => "В Telegram этого файла больше нет.",
        _ when refusal.Text == SelfDeleting => "Сообщения в этой группе Telegram стирает сам, и архив пропал бы вместе с ними. Выключите в Telegram автоудаление (оно в настройках группы) и выберите её снова.",
        RefusalReason.NoGroup => "Группа недоступна: её удалили или вы из неё вышли.",
        RefusalReason.NoRights => "В этой группе вам не разрешено отправлять файлы.",
        _ when refusal.Text.Contains("FILE_PARTS_INVALID", StringComparison.OrdinalIgnoreCase) || refusal.Text.Contains("too big", StringComparison.OrdinalIgnoreCase) => "Файл больше, чем принимает Telegram.",
        _ => refusal.Text.Any(letter => letter is >= 'а' and <= 'я') ? refusal.Text + "." : $"Telegram ответил: {refusal.Text}",
    };

    /// <summary>Оставляет в набранном только то, что бывает в api_hash.</summary>
    public static string CleanHash(string typed) => new([.. typed.ToLowerInvariant()
        .Select(letter => Lookalikes.GetValueOrDefault(letter, letter))
        .Where(letter => letter is >= '0' and <= '9' or >= 'a' and <= 'f')
        .Take(HashLength)]);

    /// <summary>По четыре знака: так набранное легко сверить глазами.</summary>
    public static string SplitHash(string hash) => string.Join(' ', hash.Chunk(4).Select(part => new string(part)));

    /// <summary>Находит api_id и api_hash в скопированном тексте. Можно вставить кусок страницы my.telegram.org.</summary>
    public static (string? ApiId, string? ApiHash) FindKeys(string text)
    {
        var hash = HashPattern().Match(text);
        var id = IdPattern().Match(HashPattern().Replace(text, " "));
        return (id.Success ? id.Value : null, hash.Success ? hash.Value.ToLowerInvariant() : null);
    }

    [GeneratedRegex("(?<![0-9a-fA-F])[0-9a-fA-F]{32}(?![0-9a-fA-F])")]
    private static partial Regex HashPattern();

    [GeneratedRegex(@"(?<![0-9a-zA-Z.])\d{4,10}(?![0-9a-zA-Z.])")]
    private static partial Regex IdPattern();
}
