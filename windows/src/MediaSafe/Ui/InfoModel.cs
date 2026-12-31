using System.Collections.ObjectModel;
using CommunityToolkit.Mvvm.ComponentModel;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Vault;

namespace MediaSafe.Ui;

/// <summary>Напоминание над лентой, на месте закреплённого сообщения.</summary>
public sealed record Tip(string Title, string Text)
{
    public static Tip Key { get; } = new("Сохраните ключ восстановления", "Без него и без пароля архив не открыть. Нажмите, это займёт минуту");
    public static Tip Insurance { get; } = new("Застрахуйте архив от удаления", "Тогда случайно удалённое в настоящем Telegram вернётся само. Нажмите, чтобы включить");
}

/// <summary>Строка сведений: «245 фотографий». Нажатие открывает галерею.</summary>
public sealed partial class InfoRow(Section section) : ObservableObject
{
    [ObservableProperty] private string text = "";

    public Section Section { get; } = section;

    public override string ToString() => Text;
}

/// <summary>Сведения о выбранной группе или категории: панель справа, как в Telegram.</summary>
public sealed partial class InfoModel : ObservableObject
{
    [ObservableProperty] private Emblem? emblem;
    [ObservableProperty] private string title = "";
    [ObservableProperty] private string about = "";

    /// <summary>Кто может заглянуть в группу.</summary>
    [ObservableProperty] private string secrecy = "";

    [ObservableProperty] private string secrecyNote = "";
    [ObservableProperty] private bool isTrouble;
    [ObservableProperty] private bool isGroup;

    /// <summary>Настоящая категория, а не «Без категории»: её можно переименовать и убрать.</summary>
    [ObservableProperty] private bool isCategory;

    [ObservableProperty] private string insurance = "";

    /// <summary>В том же порядке, что в профиле Telegram.</summary>
    private static readonly Section[] Order = [Section.Photos, Section.Videos, Section.Files, Section.Music, Section.Links, Section.Notes];

    public ObservableCollection<InfoRow> Rows { get; } = [];

    internal void Show(PlaceRow? place, Archive? archive, ChatInfo? chat, int[] counts, string about)
    {
        if (place is null || archive is null)
        {
            Clear();
            return;
        }
        (Emblem, Title, About) = (place.Emblem, place.Title, about);
        IsGroup = place is ArchiveRow;
        IsCategory = place is CategoryRow { IsReal: true };
        Insurance = (place as ArchiveRow)?.Insurance ?? "";
        IsTrouble = chat is { IsOpen: true };
        Secrecy = !IsGroup ? $"Категория в «{archive.Title}»" : chat switch
        {
            null => "Группа в Telegram",
            { IsOpen: true } => chat.IsChannel ? "Открытый канал!" : "Открытая группа!",
            { Members: <= 1 } => chat.IsChannel ? "Закрытый канал, в нём только вы" : "Закрытая группа, в ней только вы",
            _ => $"{(chat.IsChannel ? "Закрытый канал" : "Закрытая группа")}, {Words.Members(chat.Members)}",
        };
        SecrecyNote = IsTrouble ? "Содержимое зашифровано, но сами файлы видны всем" : IsGroup ? "В настоящем Telegram здесь лежит только шифр" : "Название зашифровано, Telegram его не видит";
        Rows.Become([.. Order.Where(section => counts[(int)section] > 0).Select(section => Rows.FirstOrDefault(row => row.Section == section) ?? new InfoRow(section))]);
        foreach (var row in Rows)
        {
            var count = counts[(int)row.Section];

            row.Text = row.Section switch
            {
                Section.Photos => Words.Photos(count),
                Section.Videos => Words.Videos(count),
                Section.Music => Words.Songs(count),
                Section.Links => Words.Links(count),
                Section.Notes => Words.Notes(count),
                _ => Words.Files(count),
            };
        }
    }

    internal void Clear()
    {
        (Emblem, Title, About, Secrecy, SecrecyNote, Insurance) = (null, "", "", "", "", "");
        (IsGroup, IsCategory, IsTrouble) = (false, false, false);
        Rows.Clear();
    }
}
