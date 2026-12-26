using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Crypto;
using MediaSafe.Telegram;

namespace MediaSafe.Ui;

/// <summary>Окошко поверх главного. Закрывается кнопкой, клавишей Esc или когда дело сделано.</summary>
public abstract partial class DialogModel : ObservableObject
{
    [ObservableProperty, NotifyPropertyChangedFor(nameof(IsFree))] private bool isBusy;
    [ObservableProperty] private string error = "";

    public bool IsFree => !IsBusy;

    /// <summary>На экране ключ или пароль: снимать его нельзя.</summary>
    public virtual bool HasSecrets => false;

    public event Action? Closed;

    /// <summary>Данные вокруг могли измениться, пока окошко открыто.</summary>
    public virtual void Refresh()
    {
    }

    [RelayCommand]
    public void Close() => Closed?.Invoke();

    /// <summary>Выполняет дело и показывает отказ словами. Правда, если всё получилось.</summary>
    protected async Task<bool> Try(Func<Task> work)
    {
        if (IsBusy) return false;
        IsBusy = true;
        Error = "";
        try
        {
            await work();
            return true;
        }
        catch (Exception e) when (e is TdError or IOException or UnauthorizedAccessException or SealBrokenException)
        {
            Error = Messages.Of(e);
        }
        catch (InvalidOperationException)
        {
            // Архив заперли, пока окошко было открыто. Оно и так сейчас закроется.
        }
        finally
        {
            IsBusy = false;
        }
        return false;
    }
}

/// <summary>Вопрос с двумя кнопками.</summary>
public sealed partial class QuestionModel(string title, string text, string accept, Func<Task> work, bool dangerous = false) : DialogModel
{
    public string Title { get; } = title;
    public string Text { get; } = text;
    public string Accept { get; } = accept;
    public bool IsDangerous { get; } = dangerous;
    public bool IsCalm => !IsDangerous;

    [RelayCommand]
    private async Task Agree()
    {
        if (await Try(work)) Close();
    }
}

/// <summary>Сообщение, которое надо просто прочитать.</summary>
public sealed class NoteModel(string title, string text) : DialogModel
{
    public string Title { get; } = title;
    public string Text { get; } = text;
}

/// <summary>Название категории: новой или прежней.</summary>
public sealed partial class CategoryNameModel : DialogModel
{
    private readonly string before;
    private readonly IReadOnlyCollection<string> taken;
    private readonly Action<string> save;

    [ObservableProperty] private string name;

    public CategoryNameModel(string title, string accept, string before, IReadOnlyCollection<string> taken, Action<string> save)
    {
        (Title, Accept, this.before, this.taken, this.save) = (title, accept, before, taken, save);
        name = before;
    }

    public string Title { get; }
    public string Accept { get; }

    [RelayCommand]
    private async Task Save()
    {
        var wanted = Name.Trim();
        if (wanted.Length == 0) Error = "Напишите название.";
        else if (wanted != before && taken.Any(known => string.Equals(known, wanted, StringComparison.CurrentCultureIgnoreCase))) Error = $"Категория «{wanted}» уже есть.";
        else if (await Try(() =>
        {
            if (wanted != before) save(wanted);
            return Task.CompletedTask;
        })) Close();
    }
}

/// <summary>Что увидит Telegram, а чего не увидит.</summary>
public sealed class PrivacyModel : DialogModel;
