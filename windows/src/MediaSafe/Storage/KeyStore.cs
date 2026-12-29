using System.Text;
using MediaSafe.Crypto;

namespace MediaSafe.Storage;

/// <summary>Замок архива на этом компьютере.</summary>
public enum LockState
{
    /// <summary>Архива здесь ещё нет: ключ надо создать или принести с другого устройства.</summary>
    Empty,

    /// <summary>Ключ есть, но нужен пароль.</summary>
    Locked,

    Open,
}

/// <summary>
/// Хранит главный ключ. На диске он завёрнут дважды: паролем и средствами Windows (DPAPI). Поэтому украденный
/// файл бесполезен на другом компьютере, а на этом без пароля его не откроет даже другая программа.
/// </summary>
public sealed class KeyStore(string path, ICipher cipher, PasswordCost? cost = null)
{
    /// <summary>Короче пароль не годится: такой слишком легко подобрать.</summary>
    public const int ShortestPassword = 8;

    private readonly Lock gate = new();
    private ArchiveKey? key;

    public event Action<LockState>? Changed;

    public LockState State
    {
        get
        {
            lock (gate) return key is not null ? LockState.Open : File.Exists(path) ? LockState.Locked : LockState.Empty;
        }
    }

    /// <summary>Ключ открытого архива. Null, если архив заперт.</summary>
    public ArchiveKey? Key
    {
        get
        {
            lock (gate) return key;
        }
    }

    /// <summary>
    /// Копия ключа для работы, которую нельзя бросить на полпути: например, шифруется большое видео.
    /// Блокировка её не дожидается, а копия стирается, как только работа закончена. Null, если архив заперт.
    /// </summary>
    public ArchiveKey? Lease()
    {
        lock (gate) return key?.Copy();
    }

    /// <summary>Заводит новый архив. Прежний ключ, если он есть, затереть нельзя: вместе с ним пропал бы архив.</summary>
    public void Create(string password) => Settle(ArchiveKey.Create(), password);

    /// <summary>Принимает ключ с другого устройства. Ложь, если пароль от него неверный.</summary>
    public bool Import(string text, string itsPassword, string password)
    {
        if (RecoveryKey.Unwrap(text, itsPassword) is not { } brought) return false;
        Settle(brought, password);
        return true;
    }

    public bool Unlock(string password)
    {
        if (Read() is not { } text || RecoveryKey.Unwrap(text, password) is not { } opened) return false;
        Take(opened);
        return true;
    }

    /// <summary>Запирает архив и стирает ключ из памяти.</summary>
    public void Lock()
    {
        lock (gate)
        {
            if (key is null) return;
            key.Dispose();
            key = null;
        }
        Tell(State);
    }

    /// <summary>Подходит ли пароль. Архив от этого не открывается и не запирается.</summary>
    public bool IsRight(string password)
    {
        if (Read() is not { } text) return false;
        using var opened = RecoveryKey.Unwrap(text, password);
        return opened is not null;
    }

    /// <summary>
    /// Отвязывает этот компьютер от архива, чтобы начать заново. Прежний ключ не стирается, а откладывается
    /// рядом: вдруг пароль ещё вспомнится.
    /// </summary>
    public void SetAside()
    {
        Lock();
        if (File.Exists(path)) File.Move(path, $"{path}.{DateTime.UtcNow:yyyyMMddHHmmss}.old");
        Tell(State);
    }

    /// <summary>Меняет пароль. Сам ключ архива остаётся прежним, поэтому ничего перешифровывать не нужно.</summary>
    public bool ChangePassword(string old, string next)
    {
        if (Read() is not { } text) return false;
        using var opened = RecoveryKey.Unwrap(text, old);
        if (opened is null) return false;
        Write(opened, next);
        return true;
    }

    /// <summary>Ключ восстановления для другого устройства, завёрнутый отдельным паролем.</summary>
    public string Export(string password) => RecoveryKey.Wrap(Key ?? throw new InvalidOperationException("Архив заперт"), password, cost);

    /// <summary>Код, по которому телефон подключится сам: ключ архива и всё, что нужно для входа.</summary>
    public string Link(LinkInfo info, string password) => LinkCode.Wrap(Key ?? throw new InvalidOperationException("Архив заперт"), info, password, cost);

    private void Settle(ArchiveKey fresh, string password)
    {
        if (State != LockState.Empty)
        {
            fresh.Dispose();
            throw new InvalidOperationException("На этом компьютере уже есть архив");
        }
        Write(fresh, password);
        Take(fresh);
    }

    private void Take(ArchiveKey opened)
    {
        lock (gate)
        {
            key?.Dispose();
            key = opened;
        }
        Tell(LockState.Open);
    }

    /// <summary>О замке должны узнать все, даже если у кого-то одного при этом что-то сломалось.</summary>
    private void Tell(LockState state)
    {
        foreach (var listener in (Changed?.GetInvocationList() ?? []).Cast<Action<LockState>>())
            try
            {
                listener(state);
            }
            catch (Exception e)
            {
                ErrorLog.Write("Замок", e);
            }
    }

    private void Write(ArchiveKey key, string password) =>
        SafeFile.Write(path, cipher.Protect(Encoding.UTF8.GetBytes(RecoveryKey.Wrap(key, password, cost))));

    private string? Read() => File.Exists(path) && cipher.Unprotect(File.ReadAllBytes(path)) is { } text ? Encoding.UTF8.GetString(text) : null;
}
