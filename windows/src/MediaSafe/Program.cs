using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using MediaSafe.Storage;
using MediaSafe.Work;

namespace MediaSafe;

public static partial class Program
{
    /// <summary>Просит работающую программу закрыться и ждёт её. Так поступают установщик и удаление.</summary>
    public const string QuitFlag = "--quit";

    /// <summary>Сколько открытых видео лежит на диске: ответ в коде завершения. Спрашивает удаление программы.</summary>
    public const string CountOpenedFlag = "--opened";

    /// <summary>Стирает открытые видео. В коде завершения, сколько стереть не вышло.</summary>
    public const string EraseOpenedFlag = "--erase-opened";

    [STAThread]
    public static int Main(string[] args)
    {
        if (args.Contains(CountOpenedFlag) || args.Contains(EraseOpenedFlag)) return Math.Min(MostCounted, Trusted.CountLeft(AppPaths.Default.Trusted, new WindowsCipher(), args.Contains(EraseOpenedFlag)));
        Start(new Launch(), args.Contains(QuitFlag));
        return 0;
    }

    /// <summary>Больше в коде завершения не говорится: дальше начинаются коды сбоев Windows.</summary>
    private const int MostCounted = 200;

    /// <summary>Запускает программу или, если она уже работает с теми же данными, показывает её окно.</summary>
    public static void Start(Launch launch, bool quit)
    {
        KeepMemoryOutOfReports();
        var id = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(launch.Paths.Home.ToUpperInvariant())))[..16];
        using var single = new Mutex(initiallyOwned: false, $@"Local\MediaSafe-{id}");
        using var show = new EventWaitHandle(false, EventResetMode.AutoReset, $@"Local\MediaSafe-show-{id}");
        using var leave = new EventWaitHandle(false, EventResetMode.AutoReset, $@"Local\MediaSafe-quit-{id}");
        var first = Take(single, TimeSpan.Zero);
        if (quit)
        {
            if (!first)
            {
                leave.Set();
                first = Take(single, TimeSpan.FromSeconds(30));
            }
            if (first) single.ReleaseMutex();
            return;
        }
        if (!first)
        {
            show.Set();
            return;
        }
        // Просьбы, оставшиеся от прошлого запуска, к этому не относятся.
        leave.Reset();
        show.Reset();
        var app = new App(launch);
        var listener = new Thread(() =>
        {
            while (true)
            {
                if (WaitHandle.WaitAny([show, leave]) == 0) app.Reveal();
                else app.Leave();
            }
        }) { IsBackground = true, Name = "requests" };
        listener.Start();
        app.Run();
        single.ReleaseMutex();
    }

    /// <summary>Если программа упадёт, Windows не должна отправлять в отчёте содержимое её памяти: там могли быть открытые снимки.</summary>
    private static void KeepMemoryOutOfReports()
    {
        const uint noHeap = 1;
        WerSetFlags(noHeap);
    }

    [LibraryImport("kernel32")]
    private static partial int WerSetFlags(uint flags);

    private static bool Take(Mutex mutex, TimeSpan patience)
    {
        try
        {
            return mutex.WaitOne(patience);
        }
        catch (AbandonedMutexException)
        {
            // Прошлый запуск оборвался, но место теперь свободно.
            return true;
        }
    }
}
