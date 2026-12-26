using System.Windows.Media;
using System.Windows.Media.Imaging;
using MediaSafe.Fakes;
using MediaSafe.Papers;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Ui;

namespace MediaSafe.Tests;

/// <summary>Обои: свои до входа, обои Telegram после, выбор пользователя и работа без интернета.</summary>
public sealed class WallpapersTests : LabTests
{
    private static readonly byte[] Tgv = FakePapers.Pack("<svg viewBox=\"0 0 50 100\"><rect width=\"9\" height=\"9\"/></svg>");
    private static readonly byte[] Jpeg = FakePapers.OnStage(() => FakePapers.Save(new JpegBitmapEncoder(), 40, 60, stage => stage.DrawRectangle(Brushes.Orange, null, new(0, 0, 40, 60))));

    private static readonly FakePaper Classic = new() { Name = Backgrounds.Classic, IsPattern = true, Content = Tgv, Small = Tgv, Colors = [0xDBDDBB, 0x6BA587, 0xD5D88D, 0x88B884] };
    private static readonly FakePaper Hills = new() { Name = "hills", Content = Jpeg, Small = Jpeg, Blurred = true };
    private static readonly FakePaper Lights = new() { Name = "lights", IsPattern = true, Content = Tgv, Small = Tgv, Colors = [0x112233, 0x445566], Angle = 45, Intensity = 30, Dark = true, Inverted = true };
    private static readonly FakePaper Plain = new() { Name = "c0ffee", Colors = [0xC0FFEE] };

    private Device device = null!;

    private Wallpapers Papers => device.Engine.Papers;

    private async Task Start(params FakePaper[] papers)
    {
        Cloud.Papers.AddRange(papers);
        device = await NewDevice();
        if (papers.Contains(Classic)) await Arrived();
    }

    private Task Arrived() => Until(() => Papers.Current(dark: false).Paper.Id == Backgrounds.Classic, "классический узор Telegram");

    private string Photo(string name, int width = 60, int height = 40)
    {
        var path = Path.Combine(Directory.CreateDirectory(Path.Combine(Home, "исходные")).FullName, name);
        File.WriteAllBytes(path, FakePapers.OnStage(() => FakePapers.Save(new PngBitmapEncoder(), width, height, stage => stage.DrawRectangle(Brushes.SkyBlue, null, new(0, 0, width, height)))));
        return path;
    }

    [Fact]
    public async Task Until_telegram_answers_the_program_shows_its_own_drawings()
    {
        Cloud.Online = false;
        await Start(Hills);
        Assert.Equal(new PaperView(Paper.OwnLight), Papers.Current(dark: false));
        Assert.Equal(new PaperView(Paper.OwnDark), Papers.Current(dark: true));
        Assert.Equal([Paper.OwnLight], Papers.Gallery(dark: false));
    }

    [Fact]
    public async Task After_the_sign_in_comes_the_classic_pattern_of_telegram()
    {
        await Start(Hills, Classic, Lights);
        var light = Papers.Current(dark: false);
        Assert.Equal((PaperKind.Pattern, "dbddbb~6ba587~d5d88d~88b884", Ink.Darker, 50), (light.Paper.Kind, light.Paper.Colors, light.Paper.Ink, light.Paper.Intensity));
        Assert.Equal(Tgv, light.File!.Read());

        // В тёмной теме те же рисунки, но фон тёмный.
        var dark = Papers.Current(dark: true);
        Assert.Equal(light.File, dark.File);
        Assert.Equal((Paper.OwnDark.Colors, Ink.Lighter), (dark.Paper.Colors, dark.Paper.Ink));
    }

    [Fact]
    public async Task Everything_telegram_says_about_a_wallpaper_is_understood()
    {
        await Start(Classic, Hills, Lights, Plain);
        var gallery = Papers.Gallery(dark: false).ToDictionary(paper => paper.Id);
        Assert.Equal(new Paper { Id = "hills", Kind = PaperKind.Image, Blur = true }, gallery["hills"]);
        Assert.Equal(new Paper { Id = "lights", Kind = PaperKind.Pattern, IsDark = true, Colors = "112233~445566", Angle = 45, Ink = Ink.Glow, Intensity = 30 }, gallery["lights"]);
        Assert.Equal(new Paper { Id = "c0ffee", Kind = PaperKind.Fill, Colors = "c0ffee" }, gallery["c0ffee"]);
        Assert.Equal(["own", Backgrounds.Classic, "hills", "c0ffee", "lights"], Papers.Gallery(dark: false).Select(paper => paper.Id));
        Assert.Equal(["own", Backgrounds.Classic, "lights", Backgrounds.Classic, "hills", "c0ffee"], Papers.Gallery(dark: true).Select(paper => paper.Id));
    }

    [Fact]
    public async Task When_the_classic_is_not_in_the_list_it_is_asked_by_name()
    {
        await Start(Lights, Hills, Classic with { Listed = false });
        await Arrived();
        Assert.Contains("searchBackground", device.Td.Asked);
        Assert.Equal(["own", Backgrounds.Classic, "hills", "lights"], Papers.Gallery(dark: false).Select(paper => paper.Id));
    }

    [Fact]
    public async Task An_unreadable_pattern_is_not_used()
    {
        await Start(Classic with { Content = [1, 2, 3] });
        await Until(() => Papers.Gallery(false).Count == 2 && device.Td.Asked.Contains("deleteFile"), "узор скачался");
        await Task.Delay(200);
        Assert.Equal(Paper.OwnLight, Papers.Current(dark: false).Paper);
        Assert.Null(await Papers.Load(Papers.Gallery(false)[1]));
    }

    [Fact]
    public async Task The_chosen_wallpaper_is_there_after_a_restart_without_internet()
    {
        await Start(Classic, Lights);
        var lights = Papers.Gallery(dark: true).First(paper => paper.Id == "lights") with { Intensity = 80 };
        Assert.NotNull(await Papers.Load(lights));
        Papers.Choose(lights, dark: true);
        Assert.Equal(lights, Papers.Current(dark: true).Paper);
        await device.Crash();

        Cloud.Papers.Clear();
        Cloud.Online = false;
        await device.Start();
        Assert.Equal(lights, Papers.Current(dark: true).Paper);
        Assert.Equal(Tgv, Papers.Current(dark: true).File!.Read());
        Assert.Equal(Backgrounds.Classic, Papers.Current(dark: false).Paper.Id);
        Assert.Equal(4, Papers.Gallery(dark: true).Count);

        // Файл стёрли с диска: вместо пустоты обычный фон.
        File.Delete(Papers.Current(dark: true).File!.Path);
        Assert.Equal(Paper.OwnDark.Colors, Papers.Current(dark: true).Paper.Colors);
        Papers.Choose(null, dark: true);
        Assert.Null(device.Engine.Options.Current.DarkPaper);
    }

    [Fact]
    public async Task A_missing_file_of_the_chosen_wallpaper_is_fetched_again()
    {
        await Start(Classic, Hills);
        var hills = Papers.Gallery(dark: false).First(paper => paper.Id == "hills");
        var file = (await Papers.Load(hills))!.File!;
        Papers.Choose(hills, dark: false);
        await device.Crash();
        File.Delete(file.Path);
        await device.Start();
        await Until(() => Papers.Current(dark: false).Paper == hills, "выбранные обои скачались снова");
    }

    [Fact]
    public async Task Own_picture_is_kept_encrypted_and_the_original_may_disappear()
    {
        await Start();
        var source = Photo("Лес.png");
        var mine = (await Papers.Add(source))!;
        File.Delete(source);
        Papers.Choose(mine with { Blur = true }, dark: false);
        var file = Papers.Current(dark: false).File!;
        // Так начинается любая картинка JPEG.
        var jpeg = "JFIF"u8.ToArray();
        Assert.Equal(6, file.Read().AsSpan().IndexOf(jpeg));
        Assert.True(await PaperPainter.CanRead(Papers.Current(dark: false)));
        // На диске картинки в открытом виде нет.
        foreach (var saved in Directory.EnumerateFiles(Path.Combine(device.Folder, "papers"), "*", SearchOption.AllDirectories))
            Assert.True(File.ReadAllBytes(saved).AsSpan().IndexOf(jpeg) < 0, $"открытая картинка в файле {saved}");
        Assert.Equal(["own", mine.Id], Papers.Gallery(dark: false).Select(paper => paper.Id));
        await device.Crash();
        await device.Start();
        Assert.Equal(mine with { Blur = true }, Papers.Current(dark: false).Paper);

        Papers.Remove(mine);
        Assert.Equal(Paper.OwnLight, Papers.Current(dark: false).Paper);
        Assert.Null(device.Engine.Options.Current.LightPaper);
        var letter = Path.Combine(Home, "письмо.txt");
        File.WriteAllText(letter, "это не картинка");
        Assert.Null(await Papers.Add(letter));
        Assert.Single(Papers.Gallery(dark: false));
    }

    [Fact]
    public async Task Strange_names_never_leave_the_folder_of_the_program()
    {
        await Start(Classic, Hills with { Name = @"..\..\..\чужое" });
        var strange = Papers.Gallery(dark: false).First(paper => paper.Kind == PaperKind.Image);
        Assert.StartsWith(Path.Combine(device.Folder, "papers") + Path.DirectorySeparatorChar, (await Papers.Load(strange))!.File!.Path);
    }

    [Fact]
    public void Settings_of_the_first_version_open_with_the_usual_wallpaper()
    {
        var path = Path.Combine(Home, "settings.json");
        File.WriteAllText(path, """{ "Theme": "Dark", "LockAfterMinutes": 5 }""");
        var options = new OptionsStore(path).Current;
        Assert.Equal((ThemeChoice.Dark, 5, null, null), (options.Theme, options.LockAfterMinutes, options.LightPaper, options.DarkPaper));
        // В записи о фоне может не оказаться поля, которое появится потом.
        File.WriteAllText(path, """{ "LightPaper": { "Id": "a", "Kind": "Pattern", "Colors": "112233" } }""");
        Assert.Equal(new Paper { Id = "a", Kind = PaperKind.Pattern, Colors = "112233", Intensity = 50 }, new OptionsStore(path).Current.LightPaper);
    }

    private sealed class Desk
    {
        public List<DialogModel> Open { get; } = [];

        public void Ask(DialogModel dialog)
        {
            Open.Add(dialog);
            dialog.Closed += () => Open.Remove(dialog);
        }

        public T Top<T>() where T : DialogModel => Assert.IsType<T>(Open.Last());
    }

    [Fact]
    public async Task Gallery_shows_samples_and_applies_the_choice()
    {
        await Start(Classic, Hills, Lights);
        var (desk, themes) = (new Desk(), new Themes(device.Engine.Options, () => false));
        var gallery = new PaperGalleryModel(device.Engine, themes, desk.Ask);
        desk.Ask(gallery);
        Assert.Equal(["Фон программы", "Обои Telegram, 1", "Обои Telegram, 2", "Обои Telegram, 3"], gallery.Tiles.Select(tile => tile.Name));
        Assert.Equal(Backgrounds.Classic, gallery.Tiles.Single(tile => tile.IsChosen).Paper.Id);
        await Until(() => gallery.Tiles.All(tile => tile.View.File is not null || !tile.Paper.NeedsFile), "маленькие картинки");
        Assert.Equal("", gallery.Note);

        gallery.OpenCommand.Execute(gallery.Tiles.Single(tile => tile.Paper.Id == "lights"));
        var preview = desk.Top<PaperPreviewModel>();
        await Until(() => preview.IsReady, "рисунок в полном качестве");
        Assert.True(preview is { HasPattern: true, IsPicture: false, Intensity: 30 });
        preview.Intensity = 64.4;
        Assert.Equal(64, preview.View.Paper.Intensity);
        preview.CloseCommand.Execute(null);
        Assert.Null(device.Engine.Options.Current.LightPaper);

        gallery.OpenCommand.Execute(gallery.Tiles.Single(tile => tile.Paper.Id == "lights"));
        preview = desk.Top<PaperPreviewModel>();
        await Until(() => preview.IsReady, "рисунок в полном качестве");
        preview.Intensity = 80;
        preview.ApplyCommand.Execute(null);
        Assert.Empty(desk.Open);
        Assert.Equal(("lights", 80), (Papers.Current(dark: false).Paper.Id, Papers.Current(dark: false).Paper.Intensity));
        Assert.Equal(Backgrounds.Classic, Papers.Current(dark: true).Paper.Id);

        // Открывая выбранный фон снова, видим его с той же насыщенностью.
        var again = new PaperGalleryModel(device.Engine, themes, desk.Ask);
        again.OpenCommand.Execute(again.Tiles.Single(tile => tile.IsChosen));
        Assert.Equal(80, desk.Top<PaperPreviewModel>().Intensity);
        again.ResetCommand.Execute(null);
        Assert.Equal(Backgrounds.Classic, Papers.Current(dark: false).Paper.Id);
    }

    [Fact]
    public async Task Own_picture_stays_only_when_it_is_applied()
    {
        await Start();
        var (desk, themes) = (new Desk(), new Themes(device.Engine.Options, () => false));
        var gallery = new PaperGalleryModel(device.Engine, themes, desk.Ask);
        await gallery.Bring(Photo("Лес.png"));
        desk.Top<PaperPreviewModel>().CloseCommand.Execute(null);
        Assert.Single(Papers.Gallery(dark: false));

        await gallery.Bring(Photo("Лес.png"));
        var preview = desk.Top<PaperPreviewModel>();
        await Until(() => preview.IsReady, "картинка готова");
        Assert.True(preview is { HasPattern: false, IsPicture: true });
        preview.Blur = true;
        preview.ApplyCommand.Execute(null);
        Assert.True(Papers.Current(dark: false).Paper is { Mine: true, Blur: true });

        gallery.Refresh();
        gallery.RemoveCommand.Execute(gallery.Tiles.Single(tile => tile.Paper.Mine));
        Assert.Equal(["Фон программы"], gallery.Tiles.Select(tile => tile.Name));
        var letter = Path.Combine(Home, "письмо.txt");
        File.WriteAllText(letter, "это не картинка");
        await gallery.Bring(letter);
        Assert.Contains("не получилось", gallery.Error);
    }
}
