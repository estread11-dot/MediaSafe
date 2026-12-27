using System.Windows.Media;
using System.Windows.Media.Imaging;
using MediaSafe.Crypto;
using MediaSafe.Media;
using MediaSafe.Storage;
using MediaSafe.Vault;

namespace MediaSafe.Tests;

/// <summary>Чтение настоящих фото, видео и звука средствами Windows.</summary>
public sealed class MediaTests
{
    /// <summary>HOW=Processor проверяет чтение без видеокарты на всех образцах сразу.</summary>
    private static VideoThumbs How => Enum.TryParse<VideoThumbs>(Environment.GetEnvironmentVariable("HOW"), out var how) ? how : VideoThumbs.Card;

    private static string Sample(string name) => Path.Combine(AppContext.BaseDirectory, "vectors", "media", name);

    private static Color At(BitmapSource picture, int x, int y)
    {
        var pixel = new byte[4];
        new FormatConvertedBitmap(picture, PixelFormats.Bgr32, null, 0).CopyPixels(new System.Windows.Int32Rect(x, y, 1, 1), pixel, 4, 0);
        return Color.FromRgb(pixel[2], pixel[1], pixel[0]);
    }

    /// <summary>Файл показывает все образцы из папки SAMPLES: так видно, что умеет эта Windows.</summary>
    [Fact]
    public async Task Prints_what_this_computer_can_read()
    {
        if (Environment.GetEnvironmentVariable("SAMPLES") is not { Length: > 0 } folder) return;
        var lines = new List<string>();
        foreach (var file in Directory.EnumerateFiles(folder))
        {
            var clock = System.Diagnostics.Stopwatch.StartNew();
            var facts = await new MediaProbe(() => How).Look(file, default);
            lines.Add($"{Path.GetFileName(file)}: {facts.Type} {facts.Mime} {facts.Width}x{facts.Height} {facts.Seconds} с, снято {facts.Taken:yyyy-MM-dd HH:mm:ss zzz}, миниатюра {facts.Thumb.Length} б, за {clock.ElapsedMilliseconds} мс");
            if (facts.Thumb.Length > 0) File.WriteAllBytes(Path.Combine(Directory.CreateDirectory(Path.Combine(folder, "out")).FullName, Path.GetFileName(file) + ".jpg"), facts.Thumb);
        }
        File.WriteAllLines(Path.Combine(folder, "out", "report.txt"), lines);
    }

    [Fact]
    public async Task A_photo_taken_sideways_is_put_upright()
    {
        var facts = await new MediaProbe(() => How).Look(Sample("turned.jpg"), default);
        Assert.Equal((ItemType.Photo, "image/jpeg", 800, 1200), (facts.Type, facts.Mime, facts.Width, facts.Height));
        Assert.Equal(new DateTimeOffset(2024, 5, 6, 7, 8, 9, TimeSpan.FromHours(5)), facts.Taken);
        var thumb = Photos.Thumb(facts.Thumb, 0)!;
        Assert.Equal((320, 480), (thumb.PixelWidth, thumb.PixelHeight));
        // Красный угол был слева сверху, а после поворота он справа сверху.
        Assert.True(At(thumb, 310, 10) is { R: > 180, G: < 90 }, $"{At(thumb, 310, 10)}");
        Assert.True(At(thumb, 10, 10) is { B: > 200, R: < 160 }, $"{At(thumb, 10, 10)}");
    }

    [Theory]
    [InlineData("video.mp4", 480, 270, VideoThumbs.Card)]
    [InlineData("turned.mp4", 270, 480, VideoThumbs.Card)]
    [InlineData("video.mp4", 480, 270, VideoThumbs.Processor)]
    [InlineData("turned.mp4", 270, 480, VideoThumbs.Processor)]
    public async Task A_video_gives_its_size_length_date_and_picture(string name, int width, int height, VideoThumbs how)
    {
        var facts = await new MediaProbe(() => how).Look(Sample(name), default);
        Assert.Equal((ItemType.Video, width, height), (facts.Type, facts.Width, facts.Height));
        Assert.InRange(facts.Seconds, 5.9, 6.2);
        Assert.Equal(new DateTimeOffset(2024, 5, 6, 7, 8, 9, TimeSpan.Zero), facts.Taken);
        var thumb = Photos.Thumb(facts.Thumb, 0)!;
        Assert.Equal((width, height), (thumb.PixelWidth, thumb.PixelHeight));
        // Не чёрный прямоугольник: в разных местах разные цвета.
        Assert.True(Enumerable.Range(1, 8).Select(i => At(thumb, width * i / 9, height / 2)).Distinct().Count() > 3);
    }

    /// <summary>Видеокарта и процессор делают одну и ту же картинку: тем же боком и тех же цветов.</summary>
    [Theory]
    [InlineData("video.mp4")]
    [InlineData("turned.mp4")]
    public async Task The_processor_makes_the_same_picture_as_the_video_card(string name)
    {
        var (card, processor) = (await Picture(VideoThumbs.Card), await Picture(VideoThumbs.Processor));
        Assert.Equal((card.PixelWidth, card.PixelHeight), (processor.PixelWidth, processor.PixelHeight));
        // Кадры могут быть соседними, а в видео кое-что движется: сходиться должно почти всё, но не всё.
        var places = Enumerable.Range(1, 11).SelectMany(x => Enumerable.Range(1, 11).Select(y => (X: card.PixelWidth * x / 12, Y: card.PixelHeight * y / 12))).ToList();
        var same = places.Count(at => (At(card, at.X, at.Y), At(processor, at.X, at.Y)) is var (one, other) && Math.Abs(one.R - other.R) + Math.Abs(one.G - other.G) + Math.Abs(one.B - other.B) < 60);
        Assert.True(same > places.Count * 0.7, $"сошлись {same} точек из {places.Count}");

        async Task<BitmapSource> Picture(VideoThumbs how) => Photos.Thumb((await new MediaProbe(() => how).Look(Sample(name), default)).Thumb, 0)!;
    }

    [Theory]
    [InlineData(VideoThumbs.Card)]
    [InlineData(VideoThumbs.Processor)]
    public async Task A_song_gives_its_length_and_a_broken_file_is_still_accepted(VideoThumbs how)
    {
        var song = await new MediaProbe(() => how).Look(Sample("sound.mp3"), default);
        Assert.Equal(ItemType.Audio, song.Type);
        Assert.InRange(song.Seconds, 4.9, 5.2);

        var folder = Directory.CreateTempSubdirectory("safe-media-");
        try
        {
            foreach (var name in new[] { "битая.jpg", "битое.mp4", "пусто.png" })
            {
                var path = Path.Combine(folder.FullName, name);
                File.WriteAllBytes(path, name[0] == 'п' ? [] : new byte[5000]);
                var facts = await new MediaProbe(() => how).Look(path, default);
                Assert.Empty(facts.Thumb);
                Assert.NotEqual(ItemType.File, facts.Type);
                using var free = new FileStream(path, FileMode.Open, FileAccess.ReadWrite, FileShare.None);
            }
        }
        finally
        {
            folder.Delete(recursive: true);
        }
    }

    /// <summary>Закрытый плеер Windows и программа не держат друг друга: иначе каждое видео навсегда занимало бы память видеокарты.</summary>
    [Fact]
    public async Task A_closed_player_does_not_stay_in_memory()
    {
        var closed = await PlayAndClose();
        for (var i = 0; i < 40 && closed.IsAlive; i++)
        {
            GC.Collect();
            GC.WaitForPendingFinalizers();
            await Task.Delay(50);
        }
        Assert.False(closed.IsAlive, "закрытый плеер остался в памяти");

        [System.Runtime.CompilerServices.MethodImpl(System.Runtime.CompilerServices.MethodImplOptions.NoInlining)]
        static async Task<WeakReference> PlayAndClose()
        {
            var player = new Playback(File.OpenRead(Sample("video.mp4")), "video/mp4");
            var patience = new CancellationTokenSource(TimeSpan.FromSeconds(10)).Token;
            await player.Opened(patience);
            Assert.NotNull(await player.Snapshot(TimeSpan.FromSeconds(1), 160, 90, patience));
            player.Dispose();
            return new WeakReference(player);
        }
    }

    /// <summary>Зашифрованное видео из памяти: открылось, перемоталось, а испорченный кусок до плеера не дошёл.</summary>
    [Fact]
    public async Task A_sealed_video_plays_seeks_and_stops_at_a_spoiled_segment()
    {
        var key = new byte[32];
        var bound = "видео"u8.ToArray();
        // Чтобы кусков было много, обычное видео дополняется пустым блоком, который плеер пропускает.
        var video = File.ReadAllBytes(Sample("video.mp4"));
        var sealedVideo = Sealer.Seal(video, key, bound);
        var source = new Memory(sealedVideo);
        using (var player = new Playback(new SealedReader([source], key, _ => bound), "video/mp4"))
        {
            await player.Opened(new CancellationTokenSource(TimeSpan.FromSeconds(10)).Token);
            Assert.False(player.HasFailed, player.Error);
            Assert.Equal((480, 270), (player.Width, player.Height));
            var first = await player.Snapshot(TimeSpan.FromSeconds(0.5), 480, 270, new CancellationTokenSource(TimeSpan.FromSeconds(10)).Token);
            var later = first;
            // Когда компьютер очень занят, плеер может ещё раз отдать прежний кадр.
            for (var i = 0; i < 5 && first!.SequenceEqual(later!); i++) later = await player.Snapshot(TimeSpan.FromSeconds(4.5), 480, 270, new CancellationTokenSource(TimeSpan.FromSeconds(10)).Token);
            Assert.NotEqual(first, later);
            Assert.InRange(player.Position.TotalSeconds, 4.4, 4.6);
        }

        sealedVideo[sealedVideo.Length / 2] ^= 1;
        using var broken = new Playback(new SealedReader([new Memory(sealedVideo)], key, _ => bound), "video/mp4");
        await broken.Opened(new CancellationTokenSource(TimeSpan.FromSeconds(10)).Token);
        Assert.True(broken.HasFailed);
    }

    private sealed class Memory(byte[] data) : ISegmentSource
    {
        public long Length => data.Length;
        public ReadOnlyMemory<byte> Read(int segment, CancellationToken stop) => data.AsMemory(segment * SealedFormat.Segment, Math.Min(SealedFormat.Segment, data.Length - segment * SealedFormat.Segment));
        public bool Discard(int segment) => false;
    }
}
