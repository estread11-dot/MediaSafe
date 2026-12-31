using System.Net;
using System.Net.Http;
using System.Text;
using System.Text.Json;
using MediaSafe.Storage;
using MediaSafe.Ui;
using MediaSafe.Work;

namespace MediaSafe.Tests;

/// <summary>Обновление программы: узнать, скачать, проверить подпись и поставить. В настоящую сеть не ходит.</summary>
public sealed class UpdatesTests : LabTests
{
    private static readonly byte[] Setup = Encoding.UTF8.GetBytes(string.Concat(Enumerable.Repeat("новый установщик ", 9000)));

    private Updates Open(FakeWeb web, string current = "1.6.0", string? key = null, Func<Options, Options>? options = null)
    {
        var store = new OptionsStore(Path.Combine(Home, "settings.json"));
        if (options is not null) store.Update(options);
        return new Updates(Path.Combine(Home, "update"), store, new FastTime(), web, new Version(current), key ?? web.Key);
    }

    [Fact]
    public async Task A_release_signed_by_the_usual_tool_is_understood()
    {
        // Описание сделал openssl, точно так же его делает tools/update.py.
        var sample = JsonDocument.Parse(File.ReadAllBytes(Path.Combine(AppContext.BaseDirectory, "vectors", "update.json"))).RootElement;
        var (release, signature, key) = (sample.GetProperty("release").GetBytesFromBase64(), sample.GetProperty("signature").GetBytesFromBase64(), sample.GetProperty("key").GetString()!);
        var web = new FakeWeb();
        web.Post(release, signature);
        using var updates = Open(web, key: key);
        var found = (await updates.Check())!;
        Assert.Equal(("9.8.7", "MediaSafe-Setup.exe", 11L), (found.Version, found.Windows!.File, found.Windows.Size));
        Assert.Equal(["Первое: «кавычки» и 🦊", "Второе"], found.Notes);

        // Поменяли одну букву, подпись или ключ: такое описание не принимается.
        foreach (var at in new[] { 0, 15, release.Length - 1 })
        {
            var other = release.ToArray();
            other[at] ^= 1;
            web.Post(other, signature);
            await Assert.ThrowsAsync<UpdateBrokenException>(() => updates.Check());
        }
        web.Post(release, signature[..^1]);
        await Assert.ThrowsAsync<UpdateBrokenException>(() => updates.Check());
        web.Post(release, signature);
        using var stranger = Open(web, key: Updates.OwnKey);
        await Assert.ThrowsAsync<UpdateBrokenException>(() => stranger.Check());
    }

    [Theory]
    [InlineData("1.6.1", true)]
    [InlineData("1.7.0", true)]
    [InlineData("1.10.0", true)]
    [InlineData("2.0.0", true)]
    [InlineData("1.6.0", false)]
    [InlineData("1.6", false)]
    [InlineData("1.5.9", false)]
    [InlineData("не номер", false)]
    public async Task Only_a_newer_version_is_offered(string version, bool isNewer)
    {
        var web = new FakeWeb();
        web.Publish(version, Setup);
        using var updates = Open(web);
        Assert.Equal(isNewer, await updates.Check() is not null);
        Assert.Equal(isNewer, updates.Found is not null);
    }

    [Fact]
    public async Task Only_the_promised_file_is_run()
    {
        var web = new FakeWeb();
        web.Publish("1.7.0", Setup, notes: "Быстрее");
        using var updates = Open(web);
        var ran = new List<(string Path, string Arguments)>();
        var left = 0;
        updates.Runner = (path, arguments) => ran.Add((path, arguments));
        updates.Launched += () => left++;
        var release = (await updates.Check())!;
        var shares = new List<double>();
        var path = await updates.Download(release, shares.Add, default);
        Assert.Equal(Setup, File.ReadAllBytes(path));
        Assert.Equal((1.0, true), (shares[^1], shares.SequenceEqual(shares.Order())));

        // После скачивания файл подменили.
        File.WriteAllBytes(path, [.. Setup.Reverse()]);
        Assert.Throws<UpdateBrokenException>(() => updates.Install(release, path));
        Assert.Equal((0, 0), (ran.Count, left));
        File.WriteAllBytes(path, Setup);
        updates.Install(release, path);
        Assert.Equal((path, "/SILENT /SUPPRESSMSGBOXES /NORESTART /UPDATE=1"), Assert.Single(ran));
        Assert.Equal(1, left);

        // На странице лежит не то: длиннее, короче или другое.
        foreach (var other in new byte[][] { [.. Setup, 1], Setup[..^1], [.. Setup.Reverse()] })
        {
            web.Pages[$"{Updates.Page}/download/v1.7.0/MediaSafe-Setup.exe"] = other;
            await Assert.ThrowsAsync<UpdateBrokenException>(() => updates.Download(release, _ => { }, default));
            Assert.False(File.Exists(path));
        }

        // Имя файла, которое увело бы его в другую папку, не принимается, даже если оно подписано.
        foreach (var name in new[] { @"..\evil.exe", "a/b.exe", "a b.exe", "", "setup.exe\n" })
        {
            web.Publish("1.7.0", Setup, name);
            release = (await updates.Check())!;
            await Assert.ThrowsAsync<UpdateBrokenException>(() => updates.Download(release, _ => { }, default));
        }
        Assert.Single(ran);
    }

    [Fact]
    public async Task The_program_looks_by_itself_only_when_allowed()
    {
        var web = new FakeWeb();
        web.Publish("1.7.0", Setup);
        using var silent = Open(web, options: options => options with { CheckUpdates = false });
        using var stop = new CancellationTokenSource();
        var running = silent.Run(stop.Token);
        await Task.Delay(1200);
        Assert.Empty(web.Asked);
        await stop.CancelAsync();
        await running;

        using var alive = Open(web, options: options => options with { CheckUpdates = true });
        using var end = new CancellationTokenSource();
        web.IsOnline = false;
        running = alive.Run(end.Token);
        // Связи нет, и это не беда: программа молчит.
        await Until(() => web.Asked.Count > 0, "первая проверка");
        Assert.Null(alive.Found);
        web.IsOnline = true;
        Assert.Equal("1.7.0", (await alive.Check())!.Version);
        await end.CancelAsync();
        await running;
    }

    [Fact]
    public async Task The_window_offers_an_update_and_explains_what_went_wrong()
    {
        var (device, _) = await NewArchive();
        await WindowTests.OnScreen(async () =>
        {
            var engine = device.Engine;
            var asked = new List<DialogModel>();
            var themes = new Themes(engine.Options, () => false);
            var shell = new ShellModel(engine, themes, asked.Add, (_, _) => { });
            var options = new OptionsModel(engine, themes, asked.Add, _ => new Emblem(System.Windows.Media.Brushes.Gray));
            Assert.False(shell.HasUpdate);

            // Страница закрыта. Программа говорит об этом, только если спросили.
            await options.CheckUpdateCommand.ExecuteAsync(null);
            Assert.Contains("пока закрыта", options.UpdateState);
            device.Web.Publish("1.6.0", Setup);
            await options.CheckUpdateCommand.ExecuteAsync(null);
            Assert.Contains("последняя версия", options.UpdateState);
            device.Web.IsOnline = false;
            await options.CheckUpdateCommand.ExecuteAsync(null);
            Assert.Contains("Нет связи с GitHub", options.UpdateState);
            device.Web.IsOnline = true;

            device.Web.Publish("1.7.0", Setup, notes: ["Ключ для знакомых", "Быстрее"]);
            await options.CheckUpdateCommand.ExecuteAsync(null);
            Assert.Equal(("Вышла версия 1.7.", "Обновить до 1.7"), (options.UpdateState, options.UpdateName));
            shell.Refresh();
            Assert.True(shell.HasUpdate);

            shell.OpenUpdateCommand.Execute(null);
            var box = Assert.IsType<UpdateModel>(asked[^1]);
            Assert.Equal(("Вышла версия 1.7", 2, true), (box.Title, box.Notes.Count, box.CanStart));
            var ran = 0;
            engine.Updates.Runner = (_, _) => ran++;
            device.Web.Pages.Remove($"{Updates.Page}/download/v1.7.0/MediaSafe-Setup.exe", out var setup);
            await box.StartCommand.ExecuteAsync(null);
            Assert.Equal((0, true), (ran, box.CanStart));
            Assert.NotEqual("", box.Error);
            device.Web.Pages[$"{Updates.Page}/download/v1.7.0/MediaSafe-Setup.exe"] = [.. setup!.Reverse()];
            await box.StartCommand.ExecuteAsync(null);
            Assert.Contains("не то, что подписано", box.Error);
            device.Web.Pages[$"{Updates.Page}/download/v1.7.0/MediaSafe-Setup.exe"] = setup!;
            await box.StartCommand.ExecuteAsync(null);
            Assert.Equal((1, ""), (ran, box.Error));
            shell.Dispose();
        });
    }

    [Theory]
    [InlineData("1.7.0", "1.7")]
    [InlineData("1.7.2", "1.7.2")]
    [InlineData("2.0.0", "2.0")]
    [InlineData("1.10", "1.10")]
    public void Numbers_are_short(string full, string expected) => Assert.Equal(expected, UpdateModel.Short(full));
}
