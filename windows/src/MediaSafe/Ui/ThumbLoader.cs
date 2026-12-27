using MediaSafe.Media;
using MediaSafe.Storage;
using MediaSafe.Telegram;

namespace MediaSafe.Ui;

/// <summary>
/// Достаёт миниатюры для того, что видно на экране. Последние запрошенные идут первыми, а то, что уже
/// прокрутили мимо, не скачивается вовсе. В памяти остаётся только несколько сотен картинок.
/// </summary>
public sealed class ThumbLoader(Engine engine)
{
    private const int AtOnce = 6, Kept = 200, Side = 480;

    private readonly List<ItemModel> wanted = [];
    private readonly LinkedList<ItemModel> kept = new();
    private readonly HashSet<ItemModel> asked = [];
    private readonly CancellationTokenSource closing = new();
    private int running;

    public void Ask(ItemModel item)
    {
        if (item.Picture is not null || !item.HasThumb || item.IsVeiled || closing.IsCancellationRequested || !asked.Add(item)) return;
        wanted.Add(item);
        Pump();
    }

    /// <summary>Архив заперли: расшифрованного в памяти остаться не должно.</summary>
    public void Close()
    {
        closing.Cancel();
        foreach (var item in kept) item.Picture = null;
        kept.Clear();
        wanted.Clear();
    }

    private void Pump()
    {
        while (running < AtOnce && wanted.Count > 0)
        {
            var item = wanted[^1];
            wanted.RemoveAt(wanted.Count - 1);
            if (item.Watchers == 0) asked.Remove(item);
            else Load(item).Watch("Миниатюра");
        }
    }

    private async Task Load(ItemModel item)
    {
        running++;
        try
        {
            var file = item.File;
            var picture = await Task.Run(async () => Photos.Thumb(await engine.Synchronizer.ThumbOf(item.ChatId, file, closing.Token), Side));
            if (closing.IsCancellationRequested || picture is null || item.IsVeiled) return;
            item.Picture = picture;
            kept.Remove(item);
            kept.AddLast(item);
            for (var old = kept.First; kept.Count > Kept && old is not null;)
            {
                var next = old.Next;
                if (old.Value.Watchers == 0)
                {
                    old.Value.Picture = null;
                    kept.Remove(old);
                }
                old = next;
            }
        }
        catch (TdError)
        {
            // Нет связи. Запросим снова, когда плитка опять появится на экране.
        }
        finally
        {
            running--;
            asked.Remove(item);
            Pump();
        }
    }
}
