using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;

namespace MediaSafe.Files;

/// <summary>Держит файл: читать его можно всем, а изменить, переименовать или стереть никто не сможет.</summary>
public sealed class FileGuard : IDisposable
{
    private readonly SafeFileHandle handle;

    private FileGuard(string path, SafeFileHandle handle, FileStamp stamp)
    {
        Path = path;
        this.handle = handle;
        Stamp = stamp;
    }

    public string Path { get; }
    public FileStamp Stamp { get; }

    /// <summary>Null, если файл ещё копируется, занят другой программой или уже исчез.</summary>
    public static FileGuard? TryOpen(string path)
    {
        var handle = Native.Open(path, Native.GenericRead, Native.ShareRead);
        if (handle.IsInvalid) return null;
        return new FileGuard(path, handle, Native.Stamp(handle));
    }

    public void Dispose() => handle.Dispose();
}

public enum EraseResult
{
    Done,

    /// <summary>Файла по этому пути уже нет.</summary>
    AlreadyGone,

    /// <summary>По этому пути теперь лежит другой файл. Его трогать нельзя.</summary>
    Different,

    /// <summary>Файл занят другой программой или Windows не даёт его стереть.</summary>
    Refused,

    /// <summary>Корзины на этом диске нет, или файл в неё не помещается. Он остался на месте.</summary>
    NoBin,
}

/// <summary>Стирает файл, который уже лежит в архиве, но только если это тот самый файл и он не изменился.</summary>
public static class Eraser
{
    public static EraseResult Erase(string path, FileStamp expected, bool toBin)
    {
        var result = EraseOnce(path, expected, toBin);
        if (result != EraseResult.Refused || !DropReadOnly(path)) return result;
        return EraseOnce(path, expected, toBin);
    }

    private static EraseResult EraseOnce(string path, FileStamp expected, bool toBin)
    {
        // Пока файл открыт здесь, никто не успеет изменить его между проверкой и удалением. Проводнику, который
        // переносит в Корзину, надо разрешить его переименовать, но записывать в него нельзя и тогда.
        using var handle = Native.Open(path, toBin ? Native.ReadAttributes | Native.GenericRead : Native.Delete | Native.ReadAttributes, toBin ? Native.ShareRead | Native.ShareDelete : Native.ShareRead, Native.OpenReparsePoint);
        if (handle.IsInvalid)
        {
            return Marshal.GetLastPInvokeError() switch
            {
                Native.ErrorFileNotFound or Native.ErrorPathNotFound => EraseResult.AlreadyGone,
                _ => EraseResult.Refused,
            };
        }
        if (Native.Stamp(handle) != expected) return EraseResult.Different;
        if (!toBin) return Native.MarkDeleted(handle) ? EraseResult.Done : EraseResult.Refused;
        var outcome = RecycleBin.Move(path);
        return outcome.Place is not null ? EraseResult.Done : outcome.IsImpossible ? EraseResult.NoBin : EraseResult.Refused;
    }

    /// <summary>Снимает пометку «только чтение»: из-за неё удалить файл может не получиться.</summary>
    private static bool DropReadOnly(string path)
    {
        try
        {
            var attributes = File.GetAttributes(path);
            if ((attributes & FileAttributes.ReadOnly) == 0) return false;
            File.SetAttributes(path, attributes & ~FileAttributes.ReadOnly);
            return true;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            return false;
        }
    }
}
