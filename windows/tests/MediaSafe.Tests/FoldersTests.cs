using MediaSafe.Fakes;
using MediaSafe.Files;
using MediaSafe.Storage;
using MediaSafe.Vault;

namespace MediaSafe.Tests;

/// <summary>Папки на компьютере: файл из папки уходит в свою категорию и убирается, только когда он точно в Telegram.</summary>
public sealed class FoldersTests : LabTests
{
    private readonly List<(string Name, bool ToBin)> erased = [];

    private string Root => Path.Combine(Home, "Папки");
    private string At(params string[] parts) => Path.Combine([Root, "Мой архив", .. parts]);

    /// <summary>В настоящую Корзину тесты ничего не кладут: файл просто стирается, а куда он ушёл бы, записано.</summary>
    private void Watch(Device device) => device.Engine.Folders.Eraser = (path, stamp, toBin) =>
    {
        var result = Eraser.Erase(path, stamp, toBin: false);
        if (result == EraseResult.Done) lock (erased) erased.Add((Path.GetFileName(path), toBin));
        return result;
    };

    private async Task<(Device Device, FakeChat Chat)> WithFolders(bool erase = false)
    {
        var (device, chat) = await NewArchive();
        Watch(device);
        await Until(() => device.Archive(chat).IsComplete, "группа просмотрена");
        Directory.CreateDirectory(Root);
        device.Engine.Options.Update(options => options with { Folders = new FolderOptions { Root = Root, Erase = erase } });
        await Until(() => Directory.Exists(At()), "папка группы");
        return (device, chat);
    }

    private static string Put(string folder, string name, int size = 50_000)
    {
        var path = Path.Combine(Directory.CreateDirectory(folder).FullName, name);
        File.WriteAllBytes(path, Content(name, size));
        return path;
    }

    private static Task Gone(params string[] paths) => Until(() => paths.All(path => !File.Exists(path)), "файлы убраны из папки");

    private static string CategoryOf(Device device, FakeChat chat, string name)
    {
        var item = device.Item(chat, name)!;
        return item.Category.Length == 0 ? "" : device.Archive(chat).Categories[item.Category].Card.Name;
    }

    [Fact]
    public async Task A_file_goes_from_the_folder_to_its_category_and_leaves_the_computer()
    {
        var (device, chat) = await WithFolders();
        device.Engine.AddCategory(chat.ChatId, "Лисы");
        await Until(() => Directory.Exists(At("Лисы")), "папка категории");
        var (fox, letter) = (Put(At("Лисы"), "Лиса.jpg"), Put(At(), "Письмо.txt"));
        await Gone(fox, letter);
        Assert.Equal(("Лисы", ""), (CategoryOf(device, chat, "Лиса.jpg"), CategoryOf(device, chat, "Письмо.txt")));
        device.Engine.Cache.Clear();
        Assert.Equal(Content("Лиса.jpg", 50_000), device.Read(chat, device.Item(chat, "Лиса.jpg")!));
        // Обычно файл уходит в Корзину, откуда его можно вернуть.
        Assert.Equal([("Лиса.jpg", true), ("Письмо.txt", true)], erased.OrderBy(file => file.Name));
        Assert.True(Directory.Exists(At("Лисы")));
        // Имена папок и категорий программа у себя хранит только зашифрованными.
        Assert.DoesNotContain("Лисы", System.Text.Encoding.UTF8.GetString(File.ReadAllBytes(Path.Combine(device.Folder, "folders.bin"))));
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task After_the_group_is_restored_the_same_folders_go_on_working(bool hasCategory)
    {
        var (device, chat) = await WithFolders();
        if (hasCategory)
        {
            device.Engine.AddCategory(chat.ChatId, "Лисы");
            await Until(() => Directory.Exists(At("Лисы")), "папка категории");
        }
        await Sent(device);
        await device.Engine.Insure(chat.ChatId);
        await Until(() => device.Engine.Reserve.ViewOf(chat.ChatId) is { Left: 0 } && device.Archive(chat).Copies.Count > 0, "застрахована");
        device.Td.DeleteByHand(chat);
        await Until(() => device.Engine.TryPlace(chat.ChatId, out var info) && info is null, "группы нет");
        await device.Engine.Rescue(chat.ChatId);
        var home = Cloud.Chats.Single(known => known.Title == "Мой архив" && known != chat);
        await Gone(Put(hasCategory ? At("Лисы") : At(), "Лиса.jpg"));
        Assert.Equal(hasCategory ? "Лисы" : "", CategoryOf(device, home, "Лиса.jpg"));
        Assert.Equal(["Мой архив"], Directory.GetDirectories(Root).Select(Path.GetFileName));
    }

    [Fact]
    public async Task Whoever_trusts_the_program_can_skip_the_bin()
    {
        var (device, chat) = await WithFolders(erase: true);
        await Gone(Put(At(), "Лиса.jpg"));
        Assert.Equal([("Лиса.jpg", false)], erased);
    }

    [Fact]
    public async Task New_folders_become_categories_and_names_follow_each_other()
    {
        var (device, chat) = await WithFolders();
        Directory.CreateDirectory(At("Новая папка"));
        var puppy = Put(At("Собаки"), "Щенок.jpg");
        await Gone(puppy);
        Assert.Equal("Собаки", CategoryOf(device, chat, "Щенок.jpg"));
        // Папка без имени категорией не становится.
        Assert.Equal(["Собаки"], device.Archive(chat).LiveCategories.Select(category => category.Name));

        // Переименовали папку: так же стала называться и категория.
        Directory.Move(At("Собаки"), At("Псы"));
        await Until(() => device.Archive(chat).LiveCategories.Single().Name == "Псы", "категория переименована вслед за папкой");
        await Task.Delay(600);
        Assert.Equal((true, false), (Directory.Exists(At("Псы")), Directory.Exists(At("Собаки"))));

        // И наоборот. Знаки, которых в именах папок не бывает, заменяются.
        var id = device.Archive(chat).LiveCategories.Single().Id;
        await device.Engine.ChangeCategory(chat.ChatId, id, card => card with { Name = "Псы: 2026/27?" });
        await Until(() => Directory.Exists(At("Псы - 2026-27")), "папка переименована вслед за категорией");
        Assert.False(Directory.Exists(At("Псы")));
        await Task.Delay(300);
        Assert.Equal("Псы: 2026/27?", device.Archive(chat).LiveCategories.Single().Name);

        // Папку стёрли, а категория осталась: папка появляется снова.
        Directory.Delete(At("Псы - 2026-27"));
        await Until(() => Directory.Exists(At("Псы - 2026-27")), "папка вернулась");

        // Категорию убрали: пустая папка исчезает вместе с ней.
        await device.Engine.ChangeCategory(chat.ChatId, id, card => card with { Gone = true });
        await Until(() => !Directory.Exists(At("Псы - 2026-27")), "папка убрана");
        await Task.Delay(500);
        Assert.Empty(device.Archive(chat).LiveCategories);
    }

    [Fact]
    public async Task Inner_folders_are_taken_whole_and_their_names_stay_in_comments()
    {
        var (device, chat) = await WithFolders();
        device.Engine.AddCategory(chat.ChatId, "Лисы");
        await Until(() => Directory.Exists(At("Лисы")), "папка категории");
        var files = new[] { Put(At("Лисы", "Лето", "у реки"), "1.jpg"), Put(At("Лисы", "Лето"), "2.jpg") };
        Put(At("Лисы"), "Thumbs.db");
        Put(At("Лисы"), "Фильм.mp4.crdownload");
        await Gone(files);
        Assert.Equal(("Лето/у реки", "Лето"), (device.Item(chat, "1.jpg")!.Comment, device.Item(chat, "2.jpg")!.Comment));
        await Until(() => !Directory.Exists(At("Лисы", "Лето")), "пустые вложенные папки убраны");
        // Недокачанное и служебное остаётся лежать.
        Assert.Equal(2, Directory.GetFiles(At("Лисы")).Length);
        Assert.Equal(2, device.Archive(chat).Items.Count);
    }

    [Fact]
    public async Task A_repeat_is_not_sent_again_and_leaves_the_folder_only_when_it_is_surely_in_telegram()
    {
        var (device, chat) = await WithFolders();
        await Pack(device, chat, Source("Лиса.jpg", 50_000));
        await Sent(device);
        var sent = device.Td.RequestsOf("sendMessage").Count;
        // Под другим именем, но содержимое то же самое.
        var copy = Path.Combine(At(), "Копия.jpg");
        File.Copy(Source("Лиса.jpg", 50_000), copy);
        await Gone(copy);
        Assert.Equal((sent, 1), (device.Td.RequestsOf("sendMessage").Count, device.Archive(chat).Items.Count));

        // Без связи проверить нельзя, и файл ждёт.
        Cloud.Online = false;
        device.Td.SetOnline(false);
        await Until(() => !device.Engine.Account.Online.Value, "связи нет");
        File.Copy(Source("Лиса.jpg", 50_000), copy);
        await Task.Delay(1200);
        Assert.True(File.Exists(copy));
        Cloud.Online = true;
        device.Td.SetOnline(true);
        await Gone(copy);
        Assert.Single(device.Archive(chat).Items);
    }

    [Fact]
    public async Task A_file_that_is_still_written_or_was_replaced_is_never_lost()
    {
        var (device, chat) = await WithFolders();
        var movie = Path.Combine(At(), "Фильм.mp4");
        using (var writer = new FileStream(movie, FileMode.Create, FileAccess.Write, FileShare.Read))
        {
            for (var i = 0; i < 8; i++)
            {
                writer.Write(Content("Фильм", 20_000));
                writer.Flush();
                await Task.Delay(60);
            }
            await Task.Delay(400);
            Assert.Empty(device.Archive(chat).Items);
        }
        await Gone(movie);
        Assert.Equal(160_000, device.Item(chat, "Фильм.mp4")!.Size);

        // Пока файл уходил, на его место положили другой с тем же именем. Он уйдёт следом, а не сотрётся.
        Cloud.BytesPerSecond = 100_000;
        var fox = Put(At(), "Лиса.jpg", 120_000);
        await Until(() => !device.Engine.Outbox.Items.IsEmpty, "лиса в очереди");
        File.WriteAllBytes(fox, Content("Другая лиса", 90_000));
        Cloud.BytesPerSecond = long.MaxValue;
        await Gone(fox);
        Assert.Equal([90_000, 120_000], device.Archive(chat).Items.Values.Where(held => held.Card.Name == "Лиса.jpg").Select(held => held.Card.Size).Order());
    }

    [Fact]
    public async Task After_a_crash_nothing_is_sent_twice_and_nothing_stays_behind()
    {
        var (device, chat) = await WithFolders();
        // Файл держит другая программа, поэтому убрать его сразу нельзя.
        device.Engine.Folders.Eraser = (_, _, _) => EraseResult.Refused;
        var fox = Put(At(), "Лиса.jpg");
        await Until(() => device.Archive(chat).Items.Count == 1 && device.Engine.Outbox.Items.IsEmpty, "отправлено");
        await Task.Delay(200);
        Assert.True(File.Exists(fox));
        var messages = chat.Messages.Count;
        await device.Crash();

        await device.Start();
        Watch(device);
        Assert.True(device.Engine.Keys.Unlock(Device.Password));
        await Gone(fox);
        Assert.Equal((messages, 1), (chat.Messages.Count, device.Archive(chat).Items.Count));
    }

    [Fact]
    public async Task While_the_archive_is_locked_files_wait()
    {
        var (device, chat) = await WithFolders();
        device.Engine.Lock();
        var (fox, dog) = (Put(At(), "Лиса.jpg"), Put(At(), "Пёс.jpg"));
        await Until(() => device.Engine.Folders.Waiting == 2, "видно, что два файла ждут");
        await Task.Delay(400);
        Assert.True(File.Exists(fox) && File.Exists(dog) && device.Engine.Outbox.Items.IsEmpty);
        Assert.True(device.Engine.Keys.Unlock(Device.Password));
        await Gone(fox, dog);
        Assert.Equal(2, device.Archive(chat).Items.Count);
        Assert.Equal(0, device.Engine.Folders.Waiting);
    }

    [Fact]
    public async Task What_is_deleted_from_the_archive_does_not_come_back_from_the_folder()
    {
        var (device, chat) = await WithFolders();
        Cloud.Online = false;
        device.Td.SetOnline(false);
        await Until(() => !device.Engine.Account.Online.Value, "связи нет");
        var fox = Put(At(), "Лиса.jpg");
        await Until(() => device.Archive(chat).Items.Count == 1, "лиса зашифрована и ждёт связи");
        await device.Engine.Erase(chat.ChatId, device.Item(chat, "Лиса.jpg")!);
        await Gone(fox);
        Assert.Equal([("Лиса.jpg", true)], erased);
        await Task.Delay(800);
        Assert.Empty(device.Archive(chat).Items);
    }

    [Fact]
    public async Task If_the_item_disappeared_from_telegram_the_file_stays()
    {
        var (device, chat) = await WithFolders();
        device.Engine.Folders.Eraser = (_, _, _) => EraseResult.Refused;
        var fox = Put(At(), "Лиса.jpg");
        await Until(() => device.Archive(chat).Items.Count == 1 && device.Engine.Outbox.Items.IsEmpty, "отправлено");
        device.Td.DeleteByHand(chat, [.. chat.Messages.Select(message => message.Id)]);
        // Обход, который успел увидеть файл в группе, должен закончиться.
        await Task.Delay(300);
        Watch(device);
        await Task.Delay(2500);
        Assert.True(File.Exists(fox));
        Assert.Empty(erased);
    }

    [Fact]
    public async Task Foreign_files_in_a_folder_with_the_same_name_are_not_touched()
    {
        var old = Put(Path.Combine(Root, "Мой архив"), "Давно лежит.jpg");
        var (device, chat) = await NewArchive();
        Watch(device);
        device.Engine.Options.Update(options => options with { Folders = new FolderOptions { Root = Root } });
        await Until(() => Directory.Exists(Path.Combine(Root, "Мой архив (2)")), "у группы своя папка");
        await Gone(Put(Path.Combine(Root, "Мой архив (2)"), "Новый.jpg"));
        Assert.True(File.Exists(old));
        Assert.Single(device.Archive(chat).Items);
        Assert.Equal(Path.Combine(Root, "Мой архив (2)"), device.Engine.Folders.PathOf(chat.ChatId, ""));
    }

    [Theory]
    [InlineData(@"C:\", "Весь диск")]
    [InlineData(@"C:\Windows\Temp", "папка Windows")]
    [InlineData(@"D:\Dropbox\Сейф", "облако")]
    [InlineData(@"D:\Яндекс.Диск\Сейф", "облако")]
    [InlineData(@"D:\Сейф", null)]
    public void Folders_in_a_cloud_or_in_windows_are_refused(string folder, string? reason) =>
        Assert.True(reason is null ? Places.Refusal(folder) is null : Places.Refusal(folder)!.Contains(reason));
}
