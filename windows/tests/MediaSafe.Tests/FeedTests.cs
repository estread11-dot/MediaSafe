using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using MediaSafe.Fakes;
using MediaSafe.Storage;
using MediaSafe.Ui;
using MediaSafe.Vault;
using MediaSafe.Work;

namespace MediaSafe.Tests;

/// <summary>Лента, как в чате Telegram: дни, альбомы, переходы и календарь.</summary>
public sealed class FeedTests : LabTests
{
    private static readonly DateTime Today = new(2027, 7, 15);

    private readonly List<DialogModel> asked = [];

    private static Task OnScreen(Func<Task> work)
    {
        var done = new TaskCompletionSource();
        var screen = new Thread(() =>
        {
            SynchronizationContext.SetSynchronizationContext(new DispatcherSynchronizationContext(Dispatcher.CurrentDispatcher));
            Dispatcher.CurrentDispatcher.BeginInvoke(async () =>
            {
                try
                {
                    await work();
                    done.SetResult();
                }
                catch (Exception e)
                {
                    done.SetException(e);
                }
                Dispatcher.CurrentDispatcher.BeginInvokeShutdown(DispatcherPriority.Background);
            });
            Dispatcher.Run();
        }) { IsBackground = true };
        screen.SetApartmentState(ApartmentState.STA);
        screen.Start();
        return done.Task;
    }

    private ShellModel Open(Device device) => new(device.Engine, new Themes(device.Engine.Options, () => false), asked.Add, (_, _) => { });

    /// <summary>Кладёт карточку прямо в каталог: так у неё может быть любой день.</summary>
    private static ItemCard Put(Device device, FakeChat chat, string name, string added, string category = "", string comment = "", int width = 1600, int height = 1200)
    {
        var type = Path.GetExtension(name) switch { ".jpg" => ItemType.Photo, ".mp4" => ItemType.Video, ".mp3" => ItemType.Audio, _ => ItemType.File };
        var moment = new DateTimeOffset(DateTime.Parse(added));
        var item = new ItemCard
        {
            Id = DocName.NewId(), Name = name, Type = type, Size = 5000, Category = category, Comment = comment, At = moment, Added = moment, Created = moment.AddYears(-3),
            Width = type is ItemType.Photo or ItemType.Video ? width : 0, Height = type is ItemType.Photo or ItemType.Video ? height : 0, Thumb = type is ItemType.Photo or ItemType.Video ? 100 : 0, Seconds = type is ItemType.Video or ItemType.Audio ? 65 : 0,
        };
        device.Engine.Catalog.Change(chat.ChatId, archive => archive.With(item, DocName.Card(DocName.NewId()).ToString()));
        return item;
    }

    /// <summary>Лента одной строкой: даты в скобках, альбом через плюс.</summary>
    private static string Look(ShellModel shell) => string.Join(" ", shell.Feed.Rows.Select(row => row is DayRow day ? $"[{day.Text}]" : string.Join("+", ((MessageRow)row).Items.Select(item => Path.GetFileNameWithoutExtension(item.Name)))));

    [Fact]
    public Task Days_are_those_when_the_items_were_added() => OnScreen(async () =>
    {
        var (device, chat) = await NewArchive();
        var year = DateTime.Today.Year;
        Put(device, chat, "б.jpg", $"{year}-12-27 09:05");
        Put(device, chat, "а.jpg", $"{year}-12-26 23:59");
        Put(device, chat, "в.pdf", $"{year}-12-27 21:30");
        Put(device, chat, "давно.jpg", $"{year - 1}-01-02 12:00");
        var shell = Open(device);
        Assert.True(shell.IsFeed);
        Assert.Equal($"[2 января {year - 1}] давно [26 декабря] а [27 декабря] б в", Look(shell));
        var last = (MessageRow)shell.Feed.Rows[^1];
        Assert.Equal(("21:30", new DateTime(year, 12, 27)), (last.Time, last.Day));
        Assert.Empty(shell.Rows);

        // Пока ищут, на месте ленты найденное, а потом она возвращается.
        shell.Search = "jpg";
        Assert.Equal((0, 3, false), (shell.Feed.Rows.Count, shell.Rows.OfType<ItemModel>().Count(), shell.IsFeed));
        shell.Search = "";
        Assert.Equal((7, 0, true), (shell.Feed.Rows.Count, shell.Rows.Count, shell.IsFeed));
    });

    [Fact]
    public Task Pictures_go_one_by_one_unless_albums_are_wanted() => OnScreen(async () =>
    {
        var (device, chat) = await NewArchive();
        for (var i = 0; i < 4; i++) Put(device, chat, $"{i}.jpg", $"2027-01-02 10:00:0{i}");
        Put(device, chat, "видео.mp4", "2027-01-02 10:00:05");
        var shell = Open(device);
        var day = DateTime.Today.Year == 2027 ? "[2 января]" : "[2 января 2027]";
        Assert.Equal((false, $"{day} 0 1 2 3 видео"), (shell.GroupsPictures, Look(shell)));
        Assert.All(shell.Feed.Rows.OfType<PictureRow>(), row => Assert.Single(row.Tiles));

        shell.GroupsPictures = true;
        Assert.Equal($"{day} 0+1+2+3+видео", Look(shell));
        Assert.True(device.Engine.Options.Current.GroupPictures);
        shell.GroupsPictures = false;
        Assert.Equal($"{day} 0 1 2 3 видео", Look(shell));
        // Снимок, который стоял в альбоме, снова занимает всю ширину сообщения.
        Assert.Equal(430, shell.Feed.Rows.OfType<PictureRow>().First().Width);
    });

    [Fact]
    public Task Pictures_added_together_become_an_album() => OnScreen(async () =>
    {
        var (device, chat) = await NewArchive();
        device.Engine.Options.Update(options => options with { GroupPictures = true });
        var foxes = device.Engine.AddCategory(chat.ChatId, "Лисы");
        for (var i = 0; i < 12; i++) Put(device, chat, $"{i}.jpg", $"2027-01-02 10:00:{i:00}", foxes);
        Put(device, chat, "видео.mp4", "2027-01-02 10:00:30", foxes);
        Put(device, chat, "подпись.jpg", "2027-01-02 10:00:31", foxes, "у реки");
        Put(device, chat, "другая.jpg", "2027-01-02 10:00:32");
        Put(device, chat, "песня.mp3", "2027-01-02 10:00:33");
        Put(device, chat, "позже.jpg", "2027-01-02 10:02:00");
        var shell = Open(device);
        Assert.Equal("[2 января 2027] 0+1+2+3+4+5+6+7+8+9 10+11+видео подпись другая песня позже".Replace(DateTime.Today.Year == 2027 ? " 2027" : " нет", ""), Look(shell));
        var rows = shell.Feed.Rows.OfType<MessageRow>().ToList();
        Assert.Equal(["", "", "у реки", "", ""], rows.OfType<PictureRow>().Select(row => row.Caption));
        // В группе над сообщением видно, из какой оно категории. У остальных названия нет: имя самой группы и так наверху.
        Assert.Equal(["Лисы", "Лисы", "Лисы", null, null, null], rows.Select(row => row.Emblem?.Name));

        // А внутри категории её название лишнее.
        shell.Place = shell.Places.OfType<CategoryRow>().First();
        Assert.Equal(3, shell.Feed.Rows.OfType<MessageRow>().Count());
        Assert.All(shell.Feed.Rows.OfType<MessageRow>(), row => Assert.Null(row.Emblem));
        shell.Place = shell.Places[0];
        Assert.Equal("Лисы", shell.Feed.Rows.OfType<MessageRow>().First().Emblem!.Name);
        shell.Place = shell.Places.OfType<CategoryRow>().First();

        // Пришло новое: прежние сообщения остались теми же самыми, ничего не мигает.
        var before = shell.Feed.Rows.ToList();
        Put(device, chat, "новое.jpg", "2027-01-03 10:00", foxes);
        shell.Refresh();
        Assert.Equal(before, shell.Feed.Rows.Take(before.Count));
        Assert.Equal(before.Count + 2, shell.Feed.Rows.Count);
    });

    [Fact]
    public void An_album_has_neither_holes_nor_overlaps()
    {
        var random = new Random(5);
        for (var count = 2; count <= Mosaic.Most; count++)
            for (var turn = 0; turn < 40; turn++)
            {
                var ratios = Enumerable.Range(0, count).Select(_ => 0.4 + random.NextDouble() * 2.4).ToList();
                var layout = Mosaic.Lay(ratios, 430);
                Assert.Equal((count, 430.0), (layout.Places.Count, layout.Width));
                Assert.InRange(layout.Height, 100, 1300);
                foreach (var row in layout.Places.GroupBy(place => place.Top))
                {
                    Assert.Equal((0.0, 430.0), (row.First().Left, row.Last().Right));
                    Assert.Single(row.Select(place => place.Height).Distinct());
                    foreach (var (one, next) in row.Zip(row.Skip(1))) Assert.Equal(one.Right + 3, next.Left);
                }
                Assert.Equal(layout.Height, layout.Places[^1].Bottom);
            }
    }

    [Theory]
    [InlineData(1.778, 242)]
    [InlineData(1.333, 323)]
    [InlineData(1, 430)]
    // Вертикальные не шире и не уже остальных: по бокам у них размытый фон.
    [InlineData(0.75, 430)]
    [InlineData(0.5625, 430)]
    [InlineData(0.2, 430)]
    // Панорама не превращается в полоску.
    [InlineData(8, 100)]
    public void Single_pictures_are_all_of_the_same_width(double ratio, double height) =>
        Assert.Equal(new Rect(0, 0, 430, height), Assert.Single(Mosaic.Lay([ratio], 430).Places));

    [Fact]
    public Task Single_pictures_are_shown_whole_and_albums_fill_their_places() => OnScreen(async () =>
    {
        var (device, chat) = await NewArchive();
        for (var i = 0; i < 3; i++) Put(device, chat, $"{i}.mp4", $"2027-01-02 10:00:0{i}", width: 1080, height: 1920);
        var shell = Open(device);
        Assert.All(shell.Feed.Rows.OfType<PictureRow>(), row => Assert.Equal((430.0, 430.0, true), (row.Width, row.Height, row.Tiles.Single().IsWhole)));
        shell.GroupsPictures = true;
        Assert.All(shell.Feed.Rows.OfType<PictureRow>().Single().Tiles, tile => Assert.False(tile.IsWhole));
    });

    [Fact]
    public void The_background_beside_a_tall_picture_is_its_own_blurred_copy()
    {
        // Верх красный, низ голубой: размытая копия крошечная, но верх и низ у неё того же цвета, а посередине они смешались.
        var jpeg = FakePapers.OnStage(() => FakePapers.Save(new JpegBitmapEncoder { QualityLevel = 100 }, 270, 480, stage =>
        {
            stage.DrawRectangle(Brushes.Red, null, new Rect(0, 0, 270, 240));
            stage.DrawRectangle(Brushes.SkyBlue, null, new Rect(0, 240, 270, 240));
        }));
        var blurred = Media.Photos.Blur(Media.Photos.Thumb(jpeg, 0)!);
        Assert.Equal((27, 48, true), (blurred.PixelWidth, blurred.PixelHeight, blurred.IsFrozen));
        var (top, middle, bottom) = (Point(2), Point(24), Point(45));
        Assert.True(top.Red > 230 && top.Blue < 30 && bottom.Blue > 220 && bottom.Red < 150, $"{top} {bottom}");
        Assert.InRange(middle.Blue, 70, 190);

        (int Red, int Blue) Point(int row)
        {
            var pixel = new byte[4];
            blurred.CopyPixels(new Int32Rect(13, row, 1, 1), pixel, 4, 0);
            return (pixel[2], pixel[0]);
        }
    }

    [Fact]
    public Task Calendar_leads_to_the_day() => OnScreen(async () =>
    {
        var (device, chat) = await NewArchive();
        Put(device, chat, "первый.pdf", "2026-12-26 10:00");
        Put(device, chat, "январь 1.jpg", "2027-01-02 10:00");
        Put(device, chat, "январь 2.jpg", "2027-01-02 18:00");
        Put(device, chat, "лето.jpg", "2027-07-01 10:00");
        var shell = Open(device);
        FeedRow? shown = null;
        shell.Feed.Revealed += row => shown = row;
        shell.Search = "лето";

        shell.OpenCalendarCommand.Execute(null);
        var calendar = Assert.IsType<CalendarModel>(asked[^1]);
        Assert.Equal("Июль 2027", calendar.Title);
        Assert.Equal([new DateTime(2027, 7, 1)], calendar.Days.Where(day => day.HasContent).Select(day => day.Day));
        for (var i = 0; i < 6; i++) calendar.PreviousCommand.Execute(null);
        Assert.Equal(("Январь 2027", 42), (calendar.Title, calendar.Days.Count));
        // 1 января 2027 года пятница: перед ним четыре пустые клетки.
        Assert.Equal(4, calendar.Days.TakeWhile(day => day.Number.Length == 0).Count());
        var second = calendar.Days.Single(day => day.HasContent);
        Assert.Equal(("2", 2, "январь 1.jpg"), (second.Number, second.Content!.Count, second.Picture!.Name));
        calendar.PickCommand.Execute(calendar.Days.First(day => day.Number == "3"));
        Assert.Null(shown);
        calendar.PickCommand.Execute(second);
        Assert.Equal((new DateTime(2027, 1, 2), true), (Assert.IsType<DayRow>(shown).Day, shell.IsFeed));

        // Дату можно и написать. Если в этот день ничего не было, видны соседние.
        shell.OpenCalendarCommand.Execute((DayRow)shown!);
        calendar = Assert.IsType<CalendarModel>(asked[^1]);
        Assert.Equal("Январь 2027", calendar.Title);
        calendar.Typed = "3 января 2027";
        calendar.FindCommand.Execute(null);
        Assert.Contains("ничего не добавляли", calendar.Error);
        Assert.Contains("2 января", calendar.Error);
        calendar.Typed = "когда-то";
        calendar.FindCommand.Execute(null);
        Assert.Contains("Не понимаю", calendar.Error);
        calendar.Typed = "26.12.2026";
        calendar.FindCommand.Execute(null);
        Assert.Equal(new DateTime(2026, 12, 26), shown!.Day);
    });

    [Theory]
    [InlineData("2 января 2027", "2027-01-02")]
    [InlineData("2 января", "2027-01-02")]
    [InlineData("2 ЯНВАРЯ 2027 года", "2027-01-02")]
    [InlineData("2.01", "2027-01-02")]
    [InlineData("02.01.2027", "2027-01-02")]
    [InlineData("2.1.27", "2027-01-02")]
    [InlineData("26 декабря", "2026-12-26")]
    [InlineData("15 июля", "2027-07-15")]
    [InlineData("16 июля", "2026-07-16")]
    [InlineData("29 февраля", "2024-02-29")]
    [InlineData("31 февраля", null)]
    [InlineData("вчера", null)]
    [InlineData("", null)]
    public void A_day_is_understood_however_it_is_written(string text, string? expected) =>
        Assert.Equal(expected is null ? null : DateTime.Parse(expected), Words.ParseDay(text, Today));

    [Fact]
    public Task Found_items_can_be_shown_among_their_neighbours() => OnScreen(async () =>
    {
        var (device, chat) = await NewArchive();
        var foxes = device.Engine.AddCategory(chat.ChatId, "Лисы");
        Put(device, chat, "лиса.jpg", "2027-01-02 10:00", foxes);
        Put(device, chat, "записка.pdf", "2027-01-05 10:00");
        var shell = Open(device);
        shell.Place = shell.Places.OfType<CategoryRow>().First();
        shell.Search = "записка";
        // Найденное показывается списком, потому что в нём видны названия.
        Assert.Equal(("записка.pdf", false), (Assert.Single(shell.Rows.OfType<ItemModel>()).Name, shell.IsFeed));
        FeedRow? shown = null;
        shell.Feed.Revealed += row => shown = row;
        shell.ShowInFeed(shell.Rows.OfType<ItemModel>().Single());
        Assert.Equal(("", true, "Мой архив"), (shell.Search, shell.IsFeed, shell.Title));
        Assert.True(Assert.IsType<PlainRow>(shown).IsFound);
        // Искать можно и по дню добавления.
        shell.Search = "2 января 2027";
        Assert.Equal("лиса.jpg", Assert.Single(shell.Rows.OfType<ItemModel>()).Name);
    });

    [Fact]
    public async Task The_day_of_adding_survives_edits()
    {
        var (device, chat) = await NewArchive();
        var item = await Pack(device, chat, Source("Лиса.jpg"));
        await Sent(device);
        var added = item.AddedAt;
        await Task.Delay(50);
        await device.Engine.Edit(chat.ChatId, item.Id, card => card with { Comment = "у реки" });
        var edited = device.Item(chat, "Лиса.jpg")!;
        Assert.True(edited.At > added);
        Assert.Equal((2, added), (edited.Rev, edited.AddedAt));
        await Sent(device);

        // Правка, которую сделала первая версия программы: дня добавления в ней нет, но его помнит сам Telegram.
        var arrived = DateTimeOffset.FromUnixTimeSeconds(chat.Messages.First(message => message.Name == DocName.Data(item.Id, 0).ToString()).Date);
        device.Engine.Catalog.Change(chat.ChatId, archive => archive with { Items = archive.Items.SetItem(item.Id, archive.Items[item.Id] with { Card = edited with { Added = null, At = added.AddDays(40) } }) });
        await device.Engine.Synchronizer.Sync(chat.ChatId, whole: true, default);
        Assert.Equal(arrived, device.Item(chat, "Лиса.jpg")!.AddedAt);
    }

    private static byte[] Square(Color color) => FakePapers.OnStage(() => FakePapers.Save(new JpegBitmapEncoder(), 64, 64, stage => stage.DrawRectangle(new SolidColorBrush(color), null, new Rect(0, 0, 64, 64))));

    [Fact]
    public Task The_group_and_its_categories_have_their_logos() => OnScreen(async () =>
    {
        var chat = Cloud.AddChat("Секретная");
        chat.Photo = Square(Colors.Orange);
        var device = await NewDevice();
        device.Engine.Keys.Create(Device.Password);
        await device.Connect(chat);
        await Until(() => device.Archive(chat).Face.Length > 0, "логотип группы скачан");
        var shell = Open(device);
        var group = (ArchiveRow)shell.Places[0];
        Assert.Equal((64, "С"), (group.Emblem!.Picture!.PixelWidth, group.Emblem.Sign));

        // Логотип сменили в самом Telegram.
        var before = device.Archive(chat).FaceKey;
        device.Td.SetPhoto(chat, Square(Colors.SkyBlue));
        await Until(() => device.Archive(chat).FaceKey != before, "новый логотип скачан");
        device.Td.SetPhoto(chat, null);
        await Until(() => device.Archive(chat).Face.Length == 0, "логотип убрали");
        shell.Refresh();
        Assert.Null(group.Emblem.Picture);

        var foxes = device.Engine.AddCategory(chat.ChatId, "Лисы", "🦊");
        var dogs = device.Engine.AddCategory(chat.ChatId, "Собаки", picture: Square(Colors.Brown));
        shell.Refresh();
        var rows = shell.Places.OfType<CategoryRow>().ToList();
        Assert.Equal(("🦊", true, true), (rows[0].Emblem!.Sign, rows[0].Emblem!.IsOwn, rows[0].Emblem!.IsCategory));
        await Until(() => rows[1].Emblem!.Picture is not null, "картинка категории показана");

        // Переименование картинку не теряет, даже на другом устройстве.
        await device.Engine.ChangeCategory(chat.ChatId, dogs, card => card with { Name = "Псы" });
        await Sent(device);
        var phone = await NewDevice("второй компьютер");
        phone.Engine.Keys.Import(device.Engine.Keys.Export(Device.Password), Device.Password, Device.Password);
        await phone.Connect(chat);
        await Until(() => phone.Archive(chat).LiveCategories.Count(card => card.Name is "Лисы" or "Псы") == 2, "категории на втором устройстве");
        var known = phone.Archive(chat).Categories[dogs];
        Assert.Equal(("Псы", 2), (known.Card.Name, known.Card.Rev));
        Assert.Equal(Square(Colors.Brown), await phone.Engine.Synchronizer.ThumbOf(chat.ChatId, known.File, default));
        Assert.Equal("🦊", phone.Archive(chat).Categories[foxes].Card.Icon);

        // Картинку убрали, остался эмодзи.
        await device.Engine.ChangeCategory(chat.ChatId, dogs, card => card with { Icon = "🐶" }, picture: []);
        shell.Refresh();
        Assert.Equal((null, "🐶"), (rows[1].Emblem!.Picture, rows[1].Emblem!.Sign));
    });
}
