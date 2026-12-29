using System.ComponentModel;
using System.Diagnostics;
using MediaSafe.Storage;

namespace MediaSafe.Ui;

/// <summary>Открывает страницы в браузере и папки в Проводнике. Содержимое архива так не открывается никогда.</summary>
public static class Links
{
    public static void Site(string address) => Start(address);

    /// <summary>Инструкция с картинками.</summary>
    public static string Help { get; } = Path.Combine(AppContext.BaseDirectory, "Инструкция.html");

    /// <summary>Открывает эту группу в обычном Telegram: там видно, что лежит только шифр.</summary>
    public static void Telegram(long chatId)
    {
        // У закрытых групп и каналов номер в ссылке пишется без «-100» в начале.
        const long shift = -1_000_000_000_000;
        if (chatId < shift) Start($"tg://privatepost?channel={shift - chatId}&post=1");
    }

    /// <summary>Открывает папку и выделяет в ней файл, который сохранил пользователь.</summary>
    public static void Show(string path) => Start("explorer.exe", $"/select,\"{path}\"");

    public static void Folder(string path) => Start("explorer.exe", $"\"{path}\"");

    private static void Start(string file, string arguments = "")
    {
        try
        {
            Process.Start(new ProcessStartInfo(file, arguments) { UseShellExecute = true })?.Dispose();
        }
        catch (Exception e) when (e is Win32Exception or FileNotFoundException)
        {
            ErrorLog.Write("Открытие ссылки", e);
        }
    }
}
