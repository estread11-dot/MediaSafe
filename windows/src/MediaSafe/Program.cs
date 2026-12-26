using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using MediaSafe.Storage;

namespace MediaSafe;

public static partial class Program
{
    /// <summary>Просит работающую программу закрыться и ждёт её. Так поступают установщик и удаление.</summary>
    public const string QuitFlag = "--quit";

    [STAThread]
    public static void Main(string[] args) => Start(new Launch(), args.Contains(QuitFlag));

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
