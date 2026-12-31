using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Files;
using MediaSafe.Storage;

namespace MediaSafe.Ui;

/// <summary>Папки на компьютере: завести, открыть, перенести в другое место.</summary>
public sealed partial class FoldersModel : DialogModel
{
    private readonly Engine engine;
    private readonly Action<DialogModel> ask;

    [ObservableProperty] private string root = "";
    [ObservableProperty, NotifyPropertyChangedFor(nameof(IsOff))] private bool isOn;

    /// <summary>Стирать исходный файл совсем, минуя Корзину.</summary>
    [ObservableProperty, NotifyPropertyChangedFor(nameof(ToBin))] private bool erase;

    public FoldersModel(Engine engine, Action<DialogModel> ask)
    {
        (this.engine, this.ask) = (engine, ask);
        var known = engine.Options.Current.Folders;
        (root, erase) = (known?.Root ?? Places.DefaultRoot, known?.Erase ?? false);
        Refresh();
    }

    public bool IsOff => !IsOn;

    public bool ToBin
    {
        get => !Erase;
        set => Erase = !value;
    }

    /// <summary>Пример, чтобы было понятно, где что лежит.</summary>
    public string Example
    {
        get
        {
            var archive = engine.Catalog.All.FirstOrDefault();
            var category = archive?.LiveCategories.FirstOrDefault()?.Name ?? "Лисы";
            return archive is null ? "" : Path.Combine(Root, FolderNames.ForFolder(archive.Title), FolderNames.ForFolder(category));
        }
    }

    public override void Refresh() => IsOn = engine.Options.Current.Folders is not null;

    partial void OnRootChanged(string value) => OnPropertyChanged(nameof(Example));

    partial void OnEraseChanged(bool value)
    {
        if (engine.Options.Current.Folders is not null) engine.Options.Update(options => options with { Folders = options.Folders! with { Erase = value } });
    }

    [RelayCommand]
    private void Choose()
    {
        var dialog = new Microsoft.Win32.OpenFolderDialog { Title = "Где держать папки архива" };
        if (Directory.Exists(Root)) dialog.InitialDirectory = Root;
        if (dialog.ShowDialog() == true) Take(dialog.FolderName);
    }

    /// <summary>Выбирает место. Уже включённые папки переезжают: в прежнем месте программа больше ничего не трогает.</summary>
    internal void Take(string folder)
    {
        // В выбранной папке могут лежать чужие вещи, поэтому свои складываем в отдельную.
        var place = string.Equals(Path.GetFileName(Path.TrimEndingDirectorySeparator(folder)), AppInfo.Name, StringComparison.OrdinalIgnoreCase) ? folder : Path.Combine(folder, AppInfo.Name);
        Error = Refusal(place);
        if (Error.Length > 0) return;
        Root = place;
        if (IsOn) TurnOn();
    }

    private string Refusal(string place) =>
        Places.Refusal(place) ?? Places.Clash(place, engine.Trusted.Root, "Здесь лежат открытые видео, и программа стала бы их снова шифровать. Выберите другую папку.") ?? "";

    [RelayCommand]
    private void TurnOn()
    {
        Error = Refusal(Root);
        if (Error.Length > 0) return;
        try
        {
            Directory.CreateDirectory(Root);
            // Поиск Windows не должен запоминать содержимое ещё не зашифрованных файлов.
            File.SetAttributes(Root, File.GetAttributes(Root) | FileAttributes.NotContentIndexed);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            Error = $"Здесь папку создать не получилось: {e.Message}";
            return;
        }
        engine.Options.Update(options => options with { Folders = new FolderOptions { Root = Root, Erase = Erase } });
        engine.Folders.Pause(false);
        Refresh();
    }

    [RelayCommand]
    private void Open() => Links.Folder(Root);

    [RelayCommand]
    private void TurnOff() => ask(new QuestionModel("Отключить папки?",
        "Сами папки и файлы в них останутся на своих местах, но программа больше не будет их трогать.", "Отключить", () =>
        {
            engine.Options.Update(options => options with { Folders = null });
            Refresh();
            return Task.CompletedTask;
        }));
}
