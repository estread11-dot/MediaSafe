namespace MediaSafe.Storage;

/// <summary>
/// Журнал сбоев самой программы. Он открыт, поэтому в него попадает только вид сбоя и место в программе.
/// Сообщения Windows туда не пишутся: в них бывают названия и пути файлов.
/// </summary>
public static class ErrorLog
{
    private const long MaxSize = 512 * 1024;
    private static readonly Lock Gate = new();
    private static string? path;

    public static void Open(string file) => path = file;

    public static void Write(string place, Exception error)
    {
        if (path is null) return;
        lock (Gate)
        {
            try
            {
                if (File.Exists(path) && new FileInfo(path).Length > MaxSize) File.Delete(path);
                Directory.CreateDirectory(Path.GetDirectoryName(path)!);
                File.AppendAllText(path, $"{DateTime.Now:yyyy-MM-dd HH:mm:ss} {place}{Environment.NewLine}{Describe(error)}{Environment.NewLine}");
            }
            catch (IOException)
            {
            }
            catch (UnauthorizedAccessException)
            {
            }
        }
    }

    private static string Describe(Exception error)
    {
        var text = new System.Text.StringBuilder();
        for (var reason = error; reason is not null; reason = reason.InnerException)
        {
            text.Append(reason.GetType().Name).Append(" 0x").Append(reason.HResult.ToString("X8"));
            // Коды отказов Telegram безобидны: «PHONE_CODE_INVALID», «FLOOD_WAIT_15».
            if (reason is Telegram.TdError refusal && refusal.Message.All(letter => char.IsAsciiLetterOrDigit(letter) || letter is '_' or ' ' or ':' or '\'')) text.Append(' ').Append(refusal.Code).Append(' ').Append(refusal.Message);
            text.AppendLine().AppendLine(reason.StackTrace);
        }
        return text.ToString();
    }

    /// <summary>Запускает работу, результата которой никто не ждёт. Сбой не теряется, а попадает в журнал.</summary>
    public static async void Watch(this Task work, string place)
    {
        try
        {
            await work.ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception e)
        {
            Write(place, e);
        }
    }
}
