using System.ComponentModel;
using System.Net;
using System.Net.Http;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Work;

namespace MediaSafe.Ui;

/// <summary>Новая версия: что в ней нового, скачивание и установка.</summary>
public sealed partial class UpdateModel : DialogModel
{
    private readonly Engine engine;
    private readonly Release release;
    private readonly CancellationTokenSource stopping = new();

    [ObservableProperty] private double percent;
    [ObservableProperty, NotifyPropertyChangedFor(nameof(CanStart))] private bool isLoading;
    [ObservableProperty] private string text = "";

    public UpdateModel(Engine engine, Release release)
    {
        (this.engine, this.release) = (engine, release);
        Closed += stopping.Cancel;
    }

    public string Title => $"Вышла версия {Short(release.Version)}";
    public IReadOnlyList<string> Notes => release.Notes;
    public string Size => Words.Size(release.Windows?.Size ?? 0);
    public bool CanStart => !IsLoading;

    /// <summary>Ноль в конце номера ни о чём не говорит: «1.7», а не «1.7.0».</summary>
    public static string Short(string version) => version.EndsWith(".0") && version.Count(letter => letter == '.') == 2 ? version[..^2] : version;

    [RelayCommand]
    private async Task Start()
    {
        if (IsLoading) return;
        (IsLoading, Error, Percent, Text) = (true, "", 0, "Скачиваю…");
        try
        {
            var progress = new Progress<double>(share => Percent = share * 100);
            var path = await engine.Updates.Download(release, ((IProgress<double>)progress).Report, stopping.Token);
            // Отменить могли и во время последней сверки, когда скачивать было уже нечего.
            stopping.Token.ThrowIfCancellationRequested();
            Text = "Устанавливаю…";
            engine.Updates.Install(release, path);
            return;
        }
        catch (OperationCanceledException)
        {
            return;
        }
        catch (Exception e) when (e is UpdateBrokenException or HttpRequestException or IOException or UnauthorizedAccessException or Win32Exception)
        {
            Error = Explain(e);
        }
        IsLoading = false;
    }

    /// <summary>Почему не вышло, словами.</summary>
    public static string Explain(Exception error) => error switch
    {
        UpdateBrokenException => "Скачалось не то, что подписано, и программа это не поставила. Попробуйте позже.",
        HttpRequestException { StatusCode: HttpStatusCode.NotFound } => "Страница программы на GitHub пока закрыта, поэтому узнать о новой версии нельзя.",
        HttpRequestException or OperationCanceledException => "Нет связи с GitHub. Проверьте интернет и попробуйте ещё раз.",
        Win32Exception => "Windows не дала запустить установщик.",
        _ => Messages.Of(error),
    };
}
