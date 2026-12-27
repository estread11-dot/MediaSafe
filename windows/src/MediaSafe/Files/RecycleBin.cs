using System.Runtime.InteropServices;
using MediaSafe.Storage;

namespace MediaSafe.Files;

/// <summary>
/// Корзина Windows. На флешках и сетевых дисках её нет, большой файл в неё может не поместиться, а кто-то её отключил.
/// Во всех этих случаях Windows молча стёрла бы файл совсем, поэтому сначала спрашиваем, попадёт ли он в Корзину.
/// </summary>
internal static class RecycleBin
{
    private const uint Silent = 0x4, NoConfirmation = 0x10, AllowUndo = 0x40, NoErrorUi = 0x400, RecycleOnDelete = 0x80000;

    /// <summary>Чем кончилось.</summary>
    /// <param name="Place">Где файл лежит в Корзине. Null, если он остался на своём месте.</param>
    /// <param name="IsImpossible">В Корзину этот файл не попадёт никогда: Windows стёрла бы его совсем.</param>
    public readonly record struct Outcome(string? Place, bool IsImpossible);

    /// <summary>Перемещает файл в Корзину без вопросов и окон.</summary>
    public static Outcome Move(string path)
    {
        var outcome = default(Outcome);
        // Проводнику нужен поток особого вида (STA).
        var clerk = new Thread(() =>
        {
            try
            {
                outcome = MoveNow(path);
            }
            catch (Exception e) when (e is COMException or IOException or UnauthorizedAccessException or ArgumentException)
            {
                ErrorLog.Write("Корзина", e);
            }
        }) { IsBackground = true, Name = "recycle bin" };
        clerk.SetApartmentState(ApartmentState.STA);
        clerk.Start();
        clerk.Join();
        return outcome;
    }

    private static Outcome MoveNow(string path)
    {
        var id = typeof(IShellItem).GUID;
        SHCreateItemFromParsingName(path, 0, id, out var item);
        var operation = (IFileOperation)new FileOperation();
        var witness = new Witness();
        operation.SetOperationFlags(Silent | NoConfirmation | AllowUndo | NoErrorUi | RecycleOnDelete);
        operation.DeleteItem(item, witness);
        try
        {
            operation.PerformOperations();
        }
        catch (COMException) when (witness.IsImpossible)
        {
            // Удаление остановили мы сами.
        }
        return new Outcome(witness.Place, witness.IsImpossible);
    }

    /// <summary>Останавливает удаление, если файл не попал бы в Корзину, и запоминает, где он там лежит.</summary>
    private sealed class Witness : IFileOperationProgressSink
    {
        private const uint RecycleIfPossible = 0x80, FileSystemPath = 0x80058000;
        private const int Ok = 0, Abort = unchecked((int)0x80004004);

        public string? Place { get; private set; }
        public bool IsImpossible { get; private set; }

        public int PreDeleteItem(uint flags, IShellItem item)
        {
            IsImpossible = (flags & RecycleIfPossible) == 0;
            return IsImpossible ? Abort : Ok;
        }

        public int PostDeleteItem(uint flags, IShellItem item, int result, IShellItem? created)
        {
            if (result >= 0 && created is not null) Place = created.GetDisplayName(FileSystemPath);
            return Ok;
        }

        public int StartOperations() => Ok;
        public int FinishOperations(int result) => Ok;
        public int PreRenameItem(uint flags, IShellItem item, string? name) => Ok;
        public int PostRenameItem(uint flags, IShellItem item, string? name, int result, IShellItem? created) => Ok;
        public int PreMoveItem(uint flags, IShellItem item, IShellItem folder, string? name) => Ok;
        public int PostMoveItem(uint flags, IShellItem item, IShellItem folder, string? name, int result, IShellItem? created) => Ok;
        public int PreCopyItem(uint flags, IShellItem item, IShellItem folder, string? name) => Ok;
        public int PostCopyItem(uint flags, IShellItem item, IShellItem folder, string? name, int result, IShellItem? created) => Ok;
        public int PreNewItem(uint flags, IShellItem folder, string? name) => Ok;
        public int PostNewItem(uint flags, IShellItem folder, string? name, string? template, uint attributes, int result, IShellItem? created) => Ok;
        public int UpdateProgress(uint total, uint done) => Ok;
        public int ResetTimer() => Ok;
        public int PauseTimer() => Ok;
        public int ResumeTimer() => Ok;
    }

    [DllImport("shell32", CharSet = CharSet.Unicode, PreserveSig = false)]
    private static extern void SHCreateItemFromParsingName(string path, nint context, in Guid id, [MarshalAs(UnmanagedType.Interface)] out IShellItem item);

    [ComImport, Guid("3ad05575-8857-4850-9277-11b85bdb8e09")]
    private class FileOperation;

    [ComImport, Guid("43826d1e-e718-42ee-bc55-a1e261c37bfe"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IShellItem
    {
        nint BindToHandler(nint context, in Guid handler, in Guid id);
        IShellItem GetParent();

        [return: MarshalAs(UnmanagedType.LPWStr)]
        string GetDisplayName(uint kind);
    }

    /// <summary>Порядок методов здесь важен: так они стоят в самой Windows.</summary>
    [ComImport, Guid("947aab5f-0a5c-4c13-b4d6-4bf7836fc9f8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IFileOperation
    {
        uint Advise(IFileOperationProgressSink sink);
        void Unadvise(uint cookie);
        void SetOperationFlags(uint flags);
        void SetProgressMessage([MarshalAs(UnmanagedType.LPWStr)] string message);
        void SetProgressDialog(nint dialog);
        void SetProperties(nint properties);
        void SetOwnerWindow(nint window);
        void ApplyPropertiesToItem(IShellItem item);
        void ApplyPropertiesToItems(nint items);
        void RenameItem(IShellItem item, [MarshalAs(UnmanagedType.LPWStr)] string name, IFileOperationProgressSink? sink);
        void RenameItems(nint items, [MarshalAs(UnmanagedType.LPWStr)] string name);
        void MoveItem(IShellItem item, IShellItem folder, [MarshalAs(UnmanagedType.LPWStr)] string? name, IFileOperationProgressSink? sink);
        void MoveItems(nint items, IShellItem folder);
        void CopyItem(IShellItem item, IShellItem folder, [MarshalAs(UnmanagedType.LPWStr)] string? name, IFileOperationProgressSink? sink);
        void CopyItems(nint items, IShellItem folder);
        void DeleteItem(IShellItem item, IFileOperationProgressSink? sink);
        void DeleteItems(nint items);
        void NewItem(IShellItem folder, uint attributes, [MarshalAs(UnmanagedType.LPWStr)] string name, [MarshalAs(UnmanagedType.LPWStr)] string? template, IFileOperationProgressSink? sink);
        void PerformOperations();

        [return: MarshalAs(UnmanagedType.Bool)]
        bool GetAnyOperationsAborted();
    }

    [ComImport, Guid("04b0f1a7-9490-44bc-96e1-4296a31252e2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IFileOperationProgressSink
    {
        [PreserveSig] int StartOperations();
        [PreserveSig] int FinishOperations(int result);
        [PreserveSig] int PreRenameItem(uint flags, IShellItem item, [MarshalAs(UnmanagedType.LPWStr)] string? name);
        [PreserveSig] int PostRenameItem(uint flags, IShellItem item, [MarshalAs(UnmanagedType.LPWStr)] string? name, int result, IShellItem? created);
        [PreserveSig] int PreMoveItem(uint flags, IShellItem item, IShellItem folder, [MarshalAs(UnmanagedType.LPWStr)] string? name);
        [PreserveSig] int PostMoveItem(uint flags, IShellItem item, IShellItem folder, [MarshalAs(UnmanagedType.LPWStr)] string? name, int result, IShellItem? created);
        [PreserveSig] int PreCopyItem(uint flags, IShellItem item, IShellItem folder, [MarshalAs(UnmanagedType.LPWStr)] string? name);
        [PreserveSig] int PostCopyItem(uint flags, IShellItem item, IShellItem folder, [MarshalAs(UnmanagedType.LPWStr)] string? name, int result, IShellItem? created);
        [PreserveSig] int PreDeleteItem(uint flags, IShellItem item);
        [PreserveSig] int PostDeleteItem(uint flags, IShellItem item, int result, IShellItem? created);
        [PreserveSig] int PreNewItem(uint flags, IShellItem folder, [MarshalAs(UnmanagedType.LPWStr)] string? name);
        [PreserveSig] int PostNewItem(uint flags, IShellItem folder, [MarshalAs(UnmanagedType.LPWStr)] string? name, [MarshalAs(UnmanagedType.LPWStr)] string? template, uint attributes, int result, IShellItem? created);
        [PreserveSig] int UpdateProgress(uint total, uint done);
        [PreserveSig] int ResetTimer();
        [PreserveSig] int PauseTimer();
        [PreserveSig] int ResumeTimer();
    }
}
