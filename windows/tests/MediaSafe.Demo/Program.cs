using System.Net.Http;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using MediaSafe.Fakes;
using MediaSafe.Storage;

namespace MediaSafe.Demo;

/// <summary>
/// Программа с учебным Telegram вместо настоящего: все экраны можно пройти без аккаунта.
/// Запуск: <c>MediaSafe.Demo.exe &lt;папка&gt; [--signed] [--speed байт_в_секунду] [--server папка] [--quit]</c>.
///
/// В папке появятся <c>data</c> (данные программы) и <c>server</c> (что «лежит в Telegram»). Подходит любой номер,
/// любой код, кроме 00000, и облачный пароль «1234». Файл <c>offline</c> в этой папке отключает связь. Файл
/// <c>drop.txt</c> со списком путей действует так, будто эти файлы перетащили в окно. <c>--place x,y,ширина,высота</c>
/// ставит окно в нужное место. Если дать двум запускам одну папку <c>--server</c>, получатся два устройства одного
/// пользователя. <c>--real</c> подключает настоящий Telegram, но данные остаются отдельными от установленной программы.
/// </summary>
public static class Program
{
    [STAThread]
    public static void Main(string[] args)
    {
        var home = Directory.CreateDirectory(Path.GetFullPath(args.FirstOrDefault(arg => !arg.StartsWith('-')) ?? "demo")).FullName;
        var cloud = new FakeCloud(After(args, "--server") ?? Path.Combine(home, "server"))
        {
            CloudPassword = "1234",
            BytesPerSecond = long.Parse(After(args, "--speed") ?? "6000000"),
        };
        cloud.Papers.AddRange(FakePapers.All);
        if (cloud.Chats.Count == 0) Fill(cloud);
        if (args.Contains("--signed")) cloud.SignedIn = true;

        FakeTdlib? library = null;
        Window? shown = null;
        var keeper = new Timer(_ =>
        {
            var dropped = Path.Combine(home, "drop.txt");
            if (File.Exists(dropped))
            {
                var files = File.ReadAllLines(dropped);
                File.Delete(dropped);
                shown?.Dispatcher.BeginInvoke(() => ((Ui.AppModel)shown.DataContext).Shell?.Accept(files));
            }
            // Окна выбора файлов учебный режим не открывает, вместо них команды: «pick имя», «key путь», «savekey путь пароль».
            var acts = Path.Combine(home, "act.txt");
            if (File.Exists(acts))
            {
                var lines = File.ReadAllLines(acts);
                File.Delete(acts);
                foreach (var line in lines)
                    // Логотип группы меняют не в программе, а в самом Telegram.
                    if (line.StartsWith("face ")) library?.SetPhoto(cloud.Chats[0], File.ReadAllBytes(line[5..]));
                    // Хозяин зашёл в обычный Telegram и стёр несколько последних сообщений или всю группу.
                    else if (line.StartsWith("vanish ")) library?.DeleteByHand(cloud.Chats[0], [.. cloud.Chats[0].Messages.TakeLast(int.Parse(line[7..])).Select(message => message.Id)]);
                    else if (line == "drown") library?.DeleteByHand(cloud.Chats[0]);
                    else shown?.Dispatcher.BeginInvoke(() => Act(shown, (Ui.AppModel)shown.DataContext, line));
            }
            var online = !File.Exists(Path.Combine(home, "offline"));
            if (online == cloud.Online || library is null) return;
            cloud.Online = online;
            library.SetOnline(online);
        }, null, 300, 300);

        MediaSafe.Program.Start(new Launch
        {
            Paths = new AppPaths(Path.Combine(home, "data")),
            Telegram = () => args.Contains("--real") ? new Telegram.TdLibrary() : library = new FakeTdlib(cloud),
            HideSecrets = args.Contains("--hide"),
            // О новых версиях учебный режим не спрашивает.
            Updates = options => new Work.Updates(Path.Combine(home, "data", "update"), options, TimeProvider.System, new NoWeb()),
            Prepare = window =>
            {
                shown = window;
                if (After(args, "--place")?.Split(',').Select(double.Parse).ToArray() is not [var x, var y, var width, var height]) return;
                (window.WindowStartupLocation, window.ShowActivated) = (WindowStartupLocation.Manual, false);
                (window.Left, window.Top, window.Width, window.Height) = (x, y, width, height);
            },
        }, args.Contains(MediaSafe.Program.QuitFlag));
        keeper.Dispose();
    }

    private static void Act(Window window, Ui.AppModel model, string line)
    {
        var (what, rest) = line.Split(' ', 2) is [var first, var second] ? (first, second) : (line, "");
        switch (what)
        {
            case "pick":
                foreach (var item in model.Shell!.Rows.OfType<Ui.ItemModel>().Concat(model.Shell.Feed.Rows.OfType<Ui.MessageRow>().SelectMany(row => row.Items)).Where(item => item.Name.StartsWith(rest)).ToList()) model.Shell.TogglePicked(item);
                break;
            case "shot":
                Shoot(window, rest);
                break;
            case "many":
                Many(EngineOf(model), int.Parse(rest));
                break;
            case "day":
                var clock = System.Diagnostics.Stopwatch.StartNew();
                model.Shell!.Feed.Reveal(DateTime.Parse(rest));
                window.Dispatcher.BeginInvoke(System.Windows.Threading.DispatcherPriority.ApplicationIdle, () => Console.WriteLine($"день {rest}: {clock.ElapsedMilliseconds} мс"));
                break;
            case "icon":
                ((Ui.CategoryModel)model.Dialog!).TakePicture(rest);
                break;
            case "key":
                _ = ((Ui.SetupModel)model.Screen!).TakeKeyFile(rest);
                break;
            case "savekey":
                var parts = rest.Split('|');
                File.WriteAllText(parts[0], EngineOf(model).Keys.Export(parts[1]));
                break;
        }
    }

    private static Engine EngineOf(Ui.AppModel model) => (Engine)typeof(Ui.AppModel).GetField("engine", System.Reflection.BindingFlags.NonPublic | System.Reflection.BindingFlags.Instance)!.GetValue(model)!;

    /// <summary>Много снимков за два с лишним года, без самих файлов: проверить, не тормозит ли окно.</summary>
    private static void Many(Engine engine, int count)
    {
        var random = new Random(7);
        var chat = engine.Catalog.All[0].ChatId;
        engine.Catalog.Change(chat, archive =>
        {
            for (var i = 0; i < count; i++)
            {
                var added = new DateTimeOffset(DateTime.Today).AddMinutes(-60.0 * i - i / 7 * 3);
                var item = new Vault.ItemCard
                {
                    Id = Vault.DocName.NewId(), Name = $"Фото {i}.jpg", Type = Vault.ItemType.Photo, Size = 3_000_000, Added = added.AddSeconds(random.Next(20)), At = added, Created = added, Thumb = 100,
                    Width = i % 3 == 0 ? 900 : 1600, Height = 1200, Comment = i % 11 == 0 ? "Подпись под снимком, иногда длинная, чтобы строки были разной высоты" : "",
                };
                archive = archive.With(item, Vault.DocName.Card(Vault.DocName.NewId()).ToString());
            }
            return archive;
        });
    }

    /// <summary>Рисует окно в файл само, без экрана: так его видно и на невидимом рабочем столе. Поверх окна подсказки и меню не попадут.</summary>
    private static void Shoot(Window window, string path)
    {
        var content = (FrameworkElement)window.Content;
        var picture = new RenderTargetBitmap((int)content.ActualWidth, (int)content.ActualHeight, 96, 96, PixelFormats.Pbgra32);
        var back = new DrawingVisual();
        using (var stage = back.RenderOpen()) stage.DrawRectangle(window.Background, null, new Rect(0, 0, content.ActualWidth, content.ActualHeight));
        picture.Render(back);
        picture.Render(content);
        var encoder = new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(picture));
        using (var file = File.Create(path + ".new")) encoder.Save(file);
        File.Move(path + ".new", path, overwrite: true);
    }

    /// <summary>Группы, в которых «пользователь уже состоит».</summary>
    private static void Fill(FakeCloud cloud)
    {
        lock (cloud.Gate)
        {
            cloud.AddChat("Мои материалы");
            cloud.AddChat("Семейный архив").Members = 4;
            cloud.AddChat("Рабочий канал", channel: true);
            cloud.AddChat("Лесные звери").Address = "lesnye_zveri";
            cloud.Save();
        }
    }

    private static string? After(string[] args, string name) => Array.IndexOf(args, name) is var at and >= 0 && at + 1 < args.Length ? args[at + 1] : null;

    private sealed class NoWeb : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken stop) => Task.FromResult(new HttpResponseMessage(System.Net.HttpStatusCode.NotFound));
    }
}
