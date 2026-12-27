using System.Collections.Immutable;
using System.Diagnostics;
using System.Text.Json.Serialization;
using MediaSafe.Crypto;
using MediaSafe.Files;
using MediaSafe.Storage;

namespace MediaSafe.Work;

/// <summary>Файл, который пользователь выбрал для архива.</summary>
public sealed record ImportJob(long ChatId, string Path, Draft Draft)
{
    /// <summary>Остался от прошлого запуска. Он мог успеть попасть в архив, и удивляться этому не надо.</summary>
    [JsonIgnore] public bool IsLeftover { get; init; }

    /// <summary>
    /// Приметы файла из папки категории. Такие файлы на диск в список не записываются: сама папка и есть список, а
    /// когда материал окажется в Telegram, файл из неё уберут. Null, если файл выбрали или перетащили в окно.
    /// </summary>
    [JsonIgnore] public FileStamp? Stamp { get; init; }

    /// <summary>О том, что с этим файлом не вышло, человек уже знает.</summary>
    [JsonIgnore] public bool IsQuiet { get; init; }
}

/// <summary>Что показать, пока файлы шифруются.</summary>
/// <param name="Name">Какой файл сейчас.</param>
/// <param name="Number">Который он по счёту.</param>
/// <param name="Total">Сколько всего.</param>
/// <param name="Fraction">Какая доля всех байтов готова.</param>
/// <param name="IsWaiting">На диске нет места. Оно освободится, когда уйдёт то, что уже зашифровано.</param>
public sealed record ImportView(string Name, int Number, int Total, double Fraction, bool IsWaiting);

/// <summary>Чем всё закончилось.</summary>
/// <param name="Added">Сколько материалов добавлено.</param>
/// <param name="Known">Такие же уже есть в архиве.</param>
/// <param name="Failed">Не получилось: файл и причина.</param>
public sealed record ImportSummary(int Added, ImmutableArray<(ImportJob Job, Twin Twin)> Known, ImmutableArray<(ImportJob Job, Exception Reason)> Failed)
{
    public static ImportSummary Empty { get; } = new(0, [], []);

    public bool IsEmpty => Added == 0 && Known.IsEmpty && Failed.IsEmpty;

    /// <summary>Файлы, о которых человек обязан узнать: их в архиве нет или это не удалось проверить.</summary>
    internal IEnumerable<ImportJob> Unsettled => Failed.Select(failure => failure.Job).Concat(Known.Where(known => !known.Twin.IsSure).Select(known => known.Job));
}

/// <summary>
/// Шифрует выбранные файлы один за другим. Ключ берёт в начале и держит до конца: если архив за это время
/// запрут, работа доделается, а копия ключа тут же сотрётся. Невыполненное переживает и перезагрузку.
/// </summary>
public sealed class Importer(KeyStore keys, Packer packer, Twins twins, Outbox outbox, Ledger ledger)
{
    private static readonly TimeSpan RoomPause = TimeSpan.FromSeconds(1);

    /// <summary>Длинный список после каждого файла не переписываем: уже принятый при повторе узнается по отпечатку.</summary>
    private const int Long = 300;

    private static readonly TimeSpan RememberEvery = TimeSpan.FromSeconds(5);

    private readonly Lock gate = new();
    private readonly Lock writing = new();
    private readonly Queue<(ImportJob Job, long Size)> queue = new();
    private CancellationTokenSource? stopping;
    private ImportSummary summary = ImportSummary.Empty;
    private ImportJob? current;
    private Task work = Task.CompletedTask;
    private string name = "";
    private bool isWaiting, isLeaving;
    private int number, total;
    private long done, doneNow, size, rememberedAt;

    /// <summary>Null, если шифровать нечего.</summary>
    public ImportView? View
    {
        get
        {
            lock (gate) return stopping is null ? null : new ImportView(name, number, total, size == 0 ? 0 : Math.Min(1, (double)(done + doneNow) / size), isWaiting);
        }
    }

    public bool IsBusy => View is not null;

    /// <summary>Итог, который человек ещё не видел. Null, если его нет или работа не закончена.</summary>
    public ImportSummary? Report
    {
        get
        {
            lock (gate) return stopping is null && !summary.IsEmpty ? summary : null;
        }
    }

    /// <summary>Человек увидел итог. До этой минуты он переживает и блокировку, и перезагрузку.</summary>
    public void ReportSeen()
    {
        lock (gate)
        {
            if (stopping is not null) return;
            summary = ImportSummary.Empty;
        }
        if (keys.Lease() is not { } key) return;
        using (key) Remember(key);
    }

    /// <summary>Файл из папки категории обработан. Null вместо повтора — принят в архив, а ошибка говорит, почему нет.</summary>
    public event Action<ImportJob, Twin?, Exception?>? Handled;

    /// <summary>Файлы, до которых ещё не дошла очередь или которые шифруются прямо сейчас.</summary>
    public IReadOnlySet<string> Paths()
    {
        lock (gate) return queue.Select(next => next.Job.Path).Concat(current is null ? [] : [current.Path]).ToHashSet(StringComparer.OrdinalIgnoreCase);
    }

    /// <summary>Ложь, если архив заперт.</summary>
    public bool Add(IReadOnlyList<ImportJob> jobs)
    {
        if (jobs.Count == 0) return true;
        var sized = jobs.Select(job => (job, SizeOf(job.Path))).ToList();
        if (keys.Lease() is not { } key) return false;
        using (key)
        {
            lock (gate)
            {
                foreach (var job in sized) queue.Enqueue(job);
                if (stopping is null)
                {
                    (name, number, total, done, doneNow, size) = (jobs[0].Draft.Name, 0, 0, 0, 0, 0);
                    stopping = new CancellationTokenSource();
                    var (own, prints, stop) = (key.Copy(), twins.Remember(), stopping.Token);
                    work = Task.Run(() => Work(own, prints, stop), CancellationToken.None);
                }
                total += sized.Count;
                size += sized.Sum(job => job.Item2);
            }
            Remember(key);
        }
        return true;
    }

    /// <summary>Архив переехал в другую группу: всё, до чего ещё не дошла очередь, пойдёт в неё.</summary>
    public void Move(long from, long to)
    {
        ImportJob Moved(ImportJob job) => job.ChatId == from ? job with { ChatId = to } : job;
        lock (gate)
        {
            var left = queue.ToArray();
            queue.Clear();
            foreach (var (job, length) in left) queue.Enqueue((Moved(job), length));
            // То, что шифруется прямо сейчас, перенаправит очередь отправки.
            if (current is not null) current = Moved(current);
            summary = summary with { Known = [.. summary.Known.Select(known => (Moved(known.Job), known.Twin))], Failed = [.. summary.Failed.Select(failed => (Moved(failed.Job), failed.Reason))] };
        }
        if (keys.Lease() is not { } key) return;
        using (key) Remember(key);
    }

    /// <summary>Доделывает то, что не успела прежняя программа: её закрыли или компьютер перезагрузился.</summary>
    public void Resume()
    {
        // О своих делах эта программа помнит сама.
        if (IsBusy || Report is not null || keys.Lease() is not { } key) return;
        using (key) Add([.. ledger.Read(key).Select(job => job with { IsLeftover = true })]);
    }

    /// <summary>Пользователь передумал. Уже зашифрованное отправится, остальное забудется.</summary>
    public Task Cancel() => Halt(leaving: false);

    /// <summary>Программа закрывается. Оставшееся продолжится, когда архив откроют снова.</summary>
    public Task Leave() => Halt(leaving: true);

    private async Task Halt(bool leaving)
    {
        Task running;
        lock (gate)
        {
            isLeaving = leaving;
            if (!leaving) queue.Clear();
            stopping?.Cancel();
            running = work;
        }
        await running.ConfigureAwait(false);
    }

    private async Task Work(ArchiveKey key, Prints prints, CancellationToken stop)
    {
        using (key)
        {
            while (Next(stop) is var (job, length))
            {
                try
                {
                    var result = await Pack(key, job, prints, stop).ConfigureAwait(false);
                    if (job.Stamp is not null) Handled?.Invoke(job, (result as PackResult.Duplicate)?.Twin, null);
                    lock (gate)
                        summary = result switch
                        {
                            // Повтор из папки, который пока не проверить, подождёт там же: говорить о нём рано.
                            PackResult.Duplicate { Twin.IsSure: false } when job.Stamp is not null => summary,
                            PackResult.Duplicate { Twin: var twin } when !(twin.IsSure && job.IsLeftover) => summary with { Known = summary.Known.Add((job, twin)) },
                            _ => summary with { Added = summary.Added + 1 },
                        };
                }
                catch (OperationCanceledException) when (stop.IsCancellationRequested)
                {
                    // Программа закрывается: недоделанный файл остаётся в списке на диске.
                    if (isLeaving) return;
                }
                catch (Exception e)
                {
                    // Один негодный файл не должен мешать остальным.
                    if (e is not (IOException or UnauthorizedAccessException)) ErrorLog.Write("Шифрование файла", e);
                    if (job.Stamp is not null) Handled?.Invoke(job, null, e);
                    // Файл в папке ещё меняется или его уже убрали: это не беда, папку просто посмотрят снова.
                    if (!job.IsQuiet && !(job.Stamp is not null && e is FileChangedException or FileNotFoundException or DirectoryNotFoundException))
                        lock (gate) summary = summary with { Failed = summary.Failed.Add((job, e)) };
                }
                bool isShort;
                lock (gate)
                {
                    (done, doneNow, current) = (done + length, 0, null);
                    isShort = queue.Count < Long;
                }
                if (isShort || Stopwatch.GetElapsedTime(rememberedAt) > RememberEvery) Remember(key);
            }
            Remember(key);
            lock (gate)
            {
                stopping!.Dispose();
                stopping = null;
                // Пока список записывался, могли выбрать ещё что-нибудь.
                if (queue.Count == 0 || isLeaving) return;
                stopping = new CancellationTokenSource();
                var (own, next) = (key.Copy(), stopping.Token);
                work = Task.Run(() => Work(own, prints, next), CancellationToken.None);
            }
        }
    }

    private (ImportJob Job, long Size)? Next(CancellationToken stop)
    {
        lock (gate)
        {
            if (stop.IsCancellationRequested || !queue.TryDequeue(out var next)) return null;
            current = next.Job;
            name = next.Job.Draft.Name;
            number++;
            return next;
        }
    }

    /// <summary>
    /// Шифрование быстрее отправки, и очередь может занять весь диск. Тогда надо не бросать остальные файлы,
    /// а подождать, пока уйдут первые.
    /// </summary>
    private async Task<PackResult> Pack(ArchiveKey key, ImportJob job, Prints prints, CancellationToken stop)
    {
        while (true)
            try
            {
                return await packer.Pack(key, job.ChatId, job.Path, job.Draft, prints, bytes => Volatile.Write(ref doneNow, bytes), stop, job.Stamp).ConfigureAwait(false);
            }
            catch (NoRoomException) when (!outbox.Items.IsEmpty)
            {
                lock (gate) isWaiting = true;
                try
                {
                    await Task.Delay(RoomPause, stop).ConfigureAwait(false);
                }
                finally
                {
                    lock (gate) isWaiting = false;
                }
            }
    }

    /// <summary>Записывает на диск всё, что ещё не принято или о чём человек пока не знает.</summary>
    private void Remember(ArchiveKey key)
    {
        lock (writing)
        {
            List<ImportJob> left;
            lock (gate) left = [.. current is null ? [] : new[] { current }, .. queue.Select(next => next.Job), .. summary.Unsettled];
            ledger.Write(key, [.. left.Where(job => job.Stamp is null)]);
            rememberedAt = Stopwatch.GetTimestamp();
        }
    }

    private static long SizeOf(string path)
    {
        try
        {
            return new FileInfo(path).Length;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            return 0;
        }
    }
}
