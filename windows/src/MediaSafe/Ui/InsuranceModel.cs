using System.Collections.ObjectModel;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;

namespace MediaSafe.Ui;

/// <summary>Группа в окошке страховки.</summary>
public sealed partial class InsuranceRow(long chatId, Emblem emblem) : ObservableObject
{
    [ObservableProperty] private string state = "";
    [ObservableProperty] private bool isInsured;
    [ObservableProperty] private bool isTrouble;

    public long ChatId { get; } = chatId;
    public Emblem Emblem { get; } = emblem;
}

/// <summary>Страховка от случайного удаления: у каких групп есть запасная и всё ли в неё скопировано.</summary>
public sealed partial class InsuranceModel : DialogModel
{
    private readonly Engine engine;
    private readonly Func<long, Emblem> emblemOf;
    private readonly Action<DialogModel> ask;

    public InsuranceModel(Engine engine, Func<long, Emblem> emblemOf, Action<DialogModel> ask)
    {
        (this.engine, this.emblemOf, this.ask) = (engine, emblemOf, ask);
        Refresh();
    }

    public ObservableCollection<InsuranceRow> Rows { get; } = [];

    public override void Refresh()
    {
        Rows.Become([.. engine.Catalog.All.Select(archive => Rows.FirstOrDefault(row => row.ChatId == archive.ChatId) ?? new InsuranceRow(archive.ChatId, emblemOf(archive.ChatId)))]);
        foreach (var row in Rows)
        {
            row.IsInsured = engine.Catalog.Find(row.ChatId)?.ReserveId is not (null or 0);
            var view = engine.Reserve.ViewOf(row.ChatId);
            row.IsTrouble = row.IsInsured && (view.IsLost || view.Trouble is not null);
            row.State = Describe(row.IsInsured, view);
        }
    }

    internal static string Describe(bool isInsured, Work.ReserveView view) => 0 switch
    {
        _ when !isInsured => "Не застрахована",
        _ when view.IsLost => "Запасной группы больше нет",
        _ when view.Trouble is { Reason: Telegram.RefusalReason.Busy } => $"Telegram просит подождать, осталось скопировать {Words.Files(view.Left)}",
        _ when view.Trouble is { } trouble => $"Копирование стоит. {Messages.Of(trouble)}",
        _ when view.Left > 0 => $"Копирую, осталось {Words.Files(view.Left)}",
        _ => "Застрахована, запасная копия есть у всего",
    };

    [RelayCommand]
    private Task Insure(InsuranceRow row) => Try(async () =>
    {
        await engine.Insure(row.ChatId);
        engine.Options.Update(options => options with { NoInsurance = false });
        Refresh();
    });

    [RelayCommand]
    private void Uninsure(InsuranceRow row) => ask(new QuestionModel($"Отключить страховку «{row.Emblem.Name}»?",
        "Новые файлы больше не будут копироваться, а удалённое в самом Telegram не вернётся. Запасная группа останется, удалить её можно в Telegram.", "Отключить", () =>
        {
            engine.Uninsure(row.ChatId);
            Refresh();
            return Task.CompletedTask;
        }));
}
