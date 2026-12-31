using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Vault;
using MediaSafe.Work;

namespace MediaSafe.Ui;

public enum StatusAction { None, CancelImport, Retry, Rescue, Resume, CancelTrust, RetryTrust }

/// <summary>Полоска над плитками: что программа делает сейчас.</summary>
/// <param name="engine">Программа без окна.</param>
/// <param name="rescue">Предложить восстановить группу из запасной.</param>
public sealed partial class StatusModel(Engine engine, Action<long> rescue) : ObservableObject
{
    private long broken;

    [ObservableProperty, NotifyPropertyChangedFor(nameof(IsShown))] private string title = "";
    [ObservableProperty] private string text = "";
    [ObservableProperty] private double percent;
    [ObservableProperty] private bool isTrouble;
    [ObservableProperty] private StatusAction action;

    /// <summary>Надпись о связи внизу списка групп, там же, где её показывает Telegram.</summary>
    [ObservableProperty] private string connection = "";

    public bool IsShown => Title.Length > 0;

    public void Refresh(DateTimeOffset now)
    {
        Connection = engine.Account.State.Value is SignIn.Loading || !engine.Account.Online.Value ? "Соединение…" : "";
        var shipments = engine.Outbox.Items;
        var view = engine.Uploader.View;
        var refused = shipments.Count(shipment => engine.Uploader.TroubleOf(shipment.Id) is not null);
        var sync = engine.Synchronizer.View;
        var fading = engine.Catalog.All.FirstOrDefault(archive => engine.TryPlace(archive.ChatId, out var info) && info is { AutoDelete: > 0 });
        var gone = engine.Catalog.All.FirstOrDefault(archive => archive.ReserveId != 0 && engine.TryPlace(archive.ChatId, out var info) && info is null);
        broken = gone?.ChatId ?? 0;
        if (gone is not null)
            Show("Группу удалили!", engine.NotCopied(gone.ChatId) is { Count: > 0 and var late }
                ? $"«{gone.Title}» в Telegram больше нет. Почти всё цело в запасной группе, но не всё успело скопироваться: не хватает {Words.Items(late)}."
                : $"«{gone.Title}» в Telegram больше нет, но все материалы целы в запасной группе.", 0, StatusAction.Rescue, trouble: true);
        else if (fading is not null && engine.TryPlace(fading.ChatId, out var place) && place is not null)
            Show("Архив сотрётся сам!", $"Выключите в Telegram автоудаление в группе «{fading.Title}»: сообщения исчезнут {Words.After(place.AutoDelete)}.", 0, trouble: true);
        else if (engine.Importer.View is { IsWaiting: true } pending)
            Show($"Жду места на диске, осталось {Words.Files(pending.Total - pending.Number + 1)}", "Оно освободится, когда уйдёт то, что уже зашифровано.", pending.Fraction * 100, StatusAction.CancelImport);
        else if (engine.Importer.View is { } import)
            Show(import.Total == 1 ? "Шифрую" : $"Шифрую {import.Number} из {import.Total}", $"«{import.Name}»", import.Fraction * 100, StatusAction.CancelImport);
        else if (view.Phase == UploadPhase.Working && shipments.FirstOrDefault(shipment => shipment.Id == view.Current) is { } current)
            Show(shipments.Length == 1 ? "Отправляю" : $"Отправляю, осталось {Words.Files(shipments.Length)}", $"{NameOf(current)}{Words.Size(view.Done)} из {Words.Size(current.Size)}", 100.0 * view.Done / Math.Max(1, current.Size));
        else if (refused > 0 && view.Phase is UploadPhase.Idle)
            Show("Telegram не принял", $"{Words.Files(refused)}. {Messages.Of(shipments.Select(shipment => engine.Uploader.TroubleOf(shipment.Id)).First(trouble => trouble is not null)!)}", 0, StatusAction.Retry, trouble: true);
        else if (shipments.Length > 0)
            Show("Ждёт отправки", view.Phase switch
            {
                UploadPhase.Offline => $"{Words.Files(shipments.Length)}. Уйдёт, когда появится связь.",
                UploadPhase.Busy => $"{Words.Files(shipments.Length)}. Telegram просит подождать до {view.BusyUntil.ToLocalTime():HH:mm}.",
                UploadPhase.Broken => "Не получается записать на диск. Проверьте, есть ли на нём место.",
                UploadPhase.SignedOut => $"{Words.Files(shipments.Length)}. Нужно войти в Telegram.",
                _ => Words.Files(shipments.Length),
            }, 100.0 * shipments.Sum(shipment => shipment.Sent) / Math.Max(1, shipments.Sum(shipment => shipment.Size)), trouble: view.Phase == UploadPhase.Broken);
        else if (engine.Trusted.View is { Trouble: { } reason, Left: var stopped })
            Show("Видео пока не открыть", $"Осталось {Words.Files(stopped)}. {Messages.Of(reason)}", 0, StatusAction.RetryTrust, trouble: true);
        else if (engine.Trusted.View is { Left: > 0 and var left } trust)
            Show(left == 1 ? "Сохраняю открытое видео" : $"Сохраняю открытые видео, осталось {left}", TitleOf(trust.Id), trust.Fraction * 100, StatusAction.CancelTrust);
        else if (engine.Folders.IsPaused && engine.Options.Current.Folders is not null)
            Show("Папки на паузе", "Новые файлы из них не шифруются.", 0, StatusAction.Resume);
        else if (engine.Folders.IsRootMissing)
            Show("Папок нет на месте", $"Не нахожу «{engine.Options.Current.Folders?.Root}». Если она на другом диске, подключите его.", 0, trouble: true);
        else if (engine.Folders.Stuck is > 0 and var stuck)
            Show("Исходные файлы остались в папках", $"{Words.Files(stuck)} уже в Telegram, но Корзины на этом диске нет. В окошке «Папки на компьютере» можно выбрать «Стереть совсем».", 0);
        else if (sync is { IsBusy: true, Left: > 3 })
            Show("Читаю каталог", $"осталось {Words.Count(sync.Left, "запись", "записи", "записей")}", 100.0 * (sync.Total - sync.Left) / Math.Max(1, sync.Total));
        else Show("", "", 0);
    }

    /// <summary>Имени файла в очереди нет, оно есть только в открытом каталоге.</summary>
    private string NameOf(Shipment shipment)
    {
        if (engine.Catalog.Find(shipment.ChatId) is not { } archive) return "";
        var content = shipment.Files.Select(file => DocName.Parse(file.Name)).FirstOrDefault(name => name is { IsCard: false })?.Id;
        return content is not null && archive.Items.TryGetValue(content, out var held) ? held.Card.IsNote ? "сообщение, " : $"«{held.Card.Name}», " : "";
    }

    private string TitleOf(string id) =>
        engine.Trusted.Find(id) is { } video && engine.Catalog.Find(video.ChatId)?.Items.GetValueOrDefault(id)?.Card is { } card ? $"«{card.Name}», {Words.Size(card.Size)}" : "";

    private void Show(string title, string text, double percent, StatusAction action = StatusAction.None, bool trouble = false) =>
        (Title, Text, Percent, Action, IsTrouble) = (title, text, percent, action, trouble);

    [RelayCommand]
    private void Act()
    {
        if (Action == StatusAction.CancelImport)
        {
            // Из папок отменённое тут же вернулось бы в работу.
            if (engine.Options.Current.Folders is not null) engine.Folders.Pause(true);
            engine.Importer.Cancel().Watch("Отмена");
        }
        else if (Action == StatusAction.Resume) engine.Folders.Pause(false);
        else if (Action == StatusAction.CancelTrust) engine.Trusted.CancelQueue().Watch("Отмена открытых видео");
        else if (Action == StatusAction.RetryTrust) engine.Trusted.Retry();
        else if (Action == StatusAction.Retry) engine.Uploader.Retry();
        else if (Action == StatusAction.Rescue && broken != 0) rescue(broken);
    }
}
