using MediaSafe.Fakes;
using MediaSafe.Telegram;
using MediaSafe.Vault;

namespace MediaSafe.Tests;

/// <summary>Страховка: запасная группа возвращает то, что удалили мимо программы, и не возвращает удалённое нарочно.</summary>
public sealed class ReserveTests : LabTests
{
    private FakeChat ReserveOf(Device device, FakeChat chat) => Cloud.Chats.Single(known => known.ChatId == device.Archive(chat).ReserveId);

    private static IEnumerable<string> Names(FakeChat chat) => chat.Messages.Select(message => message.Name).Order();

    /// <summary>В обеих группах лежит одно и то же, и ни одного файла дважды.</summary>
    private async Task Same(Device device, FakeChat chat)
    {
        await Sent(device);
        await Until(() => Names(chat).SequenceEqual(Names(ReserveOf(device, chat))), "группы совпали");
        Assert.Equal(chat.Messages.Count, chat.Messages.Select(message => message.Name).Distinct().Count());
        await Until(() => device.Engine.Reserve.ViewOf(chat.ChatId) is { Left: 0, IsLost: false, Trouble: null }, "страховка довольна");
    }

    private async Task<(Device Device, FakeChat Chat)> Insured(params string[] names)
    {
        var (device, chat) = await NewArchive();
        foreach (var name in names) await Pack(device, chat, Source(name));
        await Sent(device);
        await Until(() => device.Archive(chat).IsComplete, "группа просмотрена");
        await device.Engine.Insure(chat.ChatId);
        await Same(device, chat);
        return (device, chat);
    }

    private async Task<Device> Second(Device first, FakeChat chat, int items)
    {
        var device = await NewDevice("второе устройство");
        device.Engine.Keys.Import(first.Engine.Keys.Export(Device.Password), Device.Password, Device.Password);
        await device.Connect(chat);
        await Until(() => device.Archive(chat) is { ReserveId: not 0 } archive && archive.Items.Count == items, "архив на втором устройстве");
        return device;
    }

    private static long[] MessagesOf(FakeChat chat, Archive archive, ItemCard item) =>
        [.. chat.Messages.Where(message => message.Name.StartsWith(item.Id) || message.Name == archive.Items[item.Id].File).Select(message => message.Id)];

    [Fact]
    public async Task Everything_is_copied_inside_telegram_and_nothing_is_uploaded_twice()
    {
        var (device, chat) = await Insured("Лиса.jpg", "Прыжок.mp4");
        var reserve = ReserveOf(device, chat);
        Assert.Equal(("Мой архив, запасная", true), (reserve.Title, reserve.Archived));
        // В списке групп для выбора её нет, а чужая группа с похожим названием есть.
        Cloud.AddChat("Канистра, запасная");
        Assert.Equal(["Канистра, запасная", "Мой архив"], (await device.Engine.Chats.List()).Select(known => known.Title));
        // Три отправки: два материала по два файла и карточка о запасной группе.
        Assert.Equal(5, device.Td.RequestsOf("sendMessage").Count);
        await Pack(device, chat, Source("Ещё одна.jpg"));
        await Same(device, chat);
        Assert.Equal(7, device.Td.RequestsOf("sendMessage").Count);
        Assert.All(device.Td.RequestsOf("forwardMessages"), request => Assert.True(request.Bool("send_copy")));
    }

    [Fact]
    public async Task What_was_deleted_in_telegram_by_mistake_comes_back()
    {
        var (device, chat) = await Insured("Лиса.jpg", "Прыжок.mp4", "Пёс.jpg");
        var returned = new List<int>();
        device.Engine.Reserve.Restored += (_, count) => returned.Add(count);
        var archive = device.Archive(chat);
        var (fox, dog) = (device.Item(chat, "Лиса.jpg")!, device.Item(chat, "Пёс.jpg")!);
        device.Td.DeleteByHand(chat, [.. MessagesOf(chat, archive, fox), .. MessagesOf(chat, archive, dog)]);
        await Until(() => device.Archive(chat).Items.Count == 1, "программа заметила удаление");
        await Until(() => device.Archive(chat).Items.Count == 3 && returned.Count == 1, "материалы вернулись");
        Assert.Equal([2], returned);
        await Same(device, chat);
        device.Engine.Cache.Clear();
        Assert.Equal(Content("Лиса.jpg", 200_000), device.Read(chat, device.Item(chat, "Лиса.jpg")!));
        Assert.Equal(fox.AddedAt, device.Item(chat, "Лиса.jpg")!.AddedAt);
        // Заново ничего не загружалось.
        Assert.Equal(7, device.Td.RequestsOf("sendMessage").Count);
    }

    [Fact]
    public async Task Even_a_cleared_history_comes_back()
    {
        var (device, chat) = await Insured("Лиса.jpg", "Прыжок.mp4");
        device.Engine.AddCategory(chat.ChatId, "Лисы");
        await Same(device, chat);
        var before = Names(chat).ToList();
        device.Td.DeleteByHand(chat, [.. chat.Messages.Select(message => message.Id)]);
        await Until(() => chat.Messages.Count == before.Count, "всё вернулось");
        Assert.Equal(before, Names(chat));
        await Until(() => device.Archive(chat).Items.Count == 2 && device.Archive(chat).LiveCategories.Any(), "и материалы, и категория");
        await Same(device, chat);
    }

    [Fact]
    public async Task What_was_deleted_on_purpose_stays_deleted_everywhere()
    {
        var (device, chat) = await Insured("Лиса.jpg", "Прыжок.mp4", "Пёс.jpg");
        var second = await Second(device, chat, 3);
        var count = chat.Messages.Count;
        await device.Engine.Erase(chat.ChatId, device.Item(chat, "Лиса.jpg")!);
        await second.Engine.Erase(chat.ChatId, second.Item(chat, "Пёс.jpg")!);
        foreach (var known in new[] { device, second }) await Until(() => known.Archive(chat).Items.Count == 1, "удалено на обоих устройствах");
        // Этого времени страховке хватило бы, чтобы вернуть удалённое несколько раз.
        await Task.Delay(2500);
        Assert.Equal(count - 4, chat.Messages.Count);
        Assert.Equal(count - 4, ReserveOf(device, chat).Messages.Count);
        Assert.Equal(["Прыжок.mp4"], second.Archive(chat).Items.Values.Select(held => held.Card.Name));
    }

    [Fact]
    public async Task Two_devices_do_not_bring_back_the_same_twice()
    {
        var (device, chat) = await Insured("Лиса.jpg", "Прыжок.mp4");
        var second = await Second(device, chat, 2);
        var before = Names(chat).ToList();
        device.Td.DeleteByHand(chat, [.. chat.Messages.Select(message => message.Id)]);
        foreach (var known in new[] { device, second }) await Until(() => known.Archive(chat).Items.Count == 2, "вернулось");
        await Until(() => Names(chat).SequenceEqual(before), "лишних копий нет");
        foreach (var known in new[] { device, second }) await Until(() => known.Archive(chat).Items.Count == 2, "после уборки всё на месте");
        // Удаление после этого не оставляет в группе ничего.
        await device.Engine.Erase(chat.ChatId, device.Item(chat, "Лиса.jpg")!);
        await Until(() => chat.Messages.Count == before.Count - 2, "удалено без остатка");
    }

    [Fact]
    public async Task Deletion_noticed_after_unlocking_is_undone_too()
    {
        var (device, chat) = await Insured("Лиса.jpg");
        var ids = chat.Messages.Select(message => message.Id).ToList();
        device.Engine.Lock();
        device.Td.DeleteByHand(chat, ids);
        await Task.Delay(300);
        Assert.Empty(chat.Messages);
        Assert.True(device.Engine.Keys.Unlock(Device.Password));
        await Until(() => device.Archive(chat).Items.Count == 1 && chat.Messages.Count == ids.Count, "вернулось после открытия");
    }

    [Fact]
    public async Task A_group_deleted_as_a_whole_is_replaced_by_the_reserve()
    {
        var (device, chat) = await Insured("Лиса.jpg", "Прыжок.mp4");
        var foxes = device.Engine.AddCategory(chat.ChatId, "Лисы");
        await Same(device, chat);
        var reserve = ReserveOf(device, chat);
        device.Td.SetPhoto(chat, [.. Enumerable.Repeat((byte)7, 2000)]);
        await Until(() => device.Archive(chat).Face.Length > 0, "логотип узнан");
        // Пока связи нет, в очередь встаёт ещё один снимок, и тут группу удаляют.
        Cloud.Online = false;
        device.Td.SetOnline(false);
        await Until(() => !device.Engine.Account.Online.Value, "связи нет");
        await Pack(device, chat, Source("Опоздавший.jpg"), foxes);
        device.Td.DeleteByHand(chat);
        Cloud.Online = true;
        device.Td.SetOnline(true);
        await Until(() => device.Engine.TryPlace(chat.ChatId, out var info) && info is null, "программа заметила, что группы нет");

        await device.Engine.Rescue(chat.ChatId);
        Assert.Null(device.Engine.Catalog.Find(chat.ChatId));
        var moved = device.Engine.Catalog.Find(reserve.ChatId)!;
        Assert.Equal(["Лиса.jpg", "Опоздавший.jpg", "Прыжок.mp4"], moved.Items.Values.Select(held => held.Card.Name).Order());
        Assert.Equal(("Мой архив", false), (reserve.Title, reserve.Archived));
        await Same(device, reserve);
        Assert.NotEmpty(device.Archive(reserve).Face);
        // У новой основной группы своя новая запасная.
        Assert.NotEqual(reserve.ChatId, device.Archive(reserve).ReserveId);
        Assert.Equal(Content("Опоздавший.jpg", 200_000), device.Read(reserve, device.Item(reserve, "Опоздавший.jpg")!));
        Assert.Equal("Лисы", Assert.Single(device.Archive(reserve).LiveCategories).Name);
    }

    [Fact]
    public async Task A_lost_reserve_is_noticed_and_can_be_made_again()
    {
        var (device, chat) = await Insured("Лиса.jpg");
        var old = ReserveOf(device, chat);
        device.Td.DeleteByHand(old);
        await Pack(device, chat, Source("Пёс.jpg"));
        await Sent(device);
        await Until(() => device.Engine.Reserve.ViewOf(chat.ChatId).Trouble is not null, "копировать некуда");
        await device.Engine.Reserve.Look(chat.ChatId);
        Assert.True(device.Engine.Reserve.ViewOf(chat.ChatId).IsLost);
        await device.Engine.Insure(chat.ChatId);
        Assert.NotEqual(old.ChatId, device.Archive(chat).ReserveId);
        await Same(device, chat);
    }

    [Fact]
    public async Task A_reserve_made_again_is_followed_by_the_other_device_too()
    {
        var (device, chat) = await Insured("Лиса.jpg", "Прыжок.mp4", "Пёс.jpg");
        var second = await Second(device, chat, 3);
        await Until(() => second.Engine.Reserve.ViewOf(chat.ChatId) is { Left: 0, IsLost: false } && second.Archive(chat).Copies.Count == chat.Messages.Count, "второе устройство знает запасную группу");
        device.Td.DeleteByHand(ReserveOf(device, chat));
        await device.Engine.Reserve.Look(chat.ChatId);
        await device.Engine.Insure(chat.ChatId);
        await Same(device, chat);
        var reserve = ReserveOf(device, chat);
        await Until(() => second.Archive(chat).ReserveId == reserve.ChatId, "второе устройство узнало о новой");
        // Номера сообщений в новой группе другие. Удаление по прежним номерам стёрло бы чужое, а удалённое вернулось бы.
        await second.Engine.Erase(chat.ChatId, second.Item(chat, "Лиса.jpg")!);
        await Until(() => Names(chat).SequenceEqual(Names(reserve)) && device.Archive(chat).Items.Count == 2, "удалено в обеих группах");
        await Task.Delay(1500);
        Assert.Equal(["Пёс.jpg", "Прыжок.mp4"], device.Archive(chat).Items.Values.Select(held => held.Card.Name).Order());
        await Same(device, chat);
    }

    [Fact]
    public async Task Two_devices_restore_the_same_group_without_a_third_one()
    {
        var (device, chat) = await Insured("Лиса.jpg", "Прыжок.mp4");
        var second = await Second(device, chat, 2);
        var reserve = ReserveOf(device, chat);
        device.Td.DeleteByHand(chat);
        foreach (var known in new[] { device, second }) await Until(() => known.Engine.TryPlace(chat.ChatId, out var info) && info is null, "обе программы заметили, что группы нет");
        await device.Engine.Rescue(chat.ChatId);
        await Same(device, reserve);
        var groups = Cloud.Chats.Count;
        await second.Engine.Rescue(chat.ChatId);
        Assert.Equal(groups, Cloud.Chats.Count);
        Assert.Equal(device.Archive(reserve).ReserveId, second.Archive(reserve).ReserveId);
        Assert.Equal(2, second.Archive(reserve).Items.Count);
        await Same(second, reserve);
    }

    [Fact]
    public async Task A_card_that_was_not_copied_in_time_is_sent_again()
    {
        var (device, chat) = await Insured("Лиса.jpg", "Прыжок.mp4");
        var foxes = device.Engine.AddCategory(chat.ChatId, "Лисы");
        await device.Engine.Edit(chat.ChatId, device.Item(chat, "Лиса.jpg")!.Id, card => card with { Comment = "у реки", Category = foxes });
        await Same(device, chat);
        var reserve = ReserveOf(device, chat);
        // Группу удалили в тот миг, когда сами файлы уже скопировались, а последние карточки ещё нет.
        var archive = device.Archive(chat);
        string[] cards = [archive.Items.Values.Single(held => held.Card.Name == "Лиса.jpg").File, archive.Items.Values.Single(held => held.Card.Name == "Прыжок.mp4").File, archive.Categories[foxes].File];
        device.Td.DeleteByHand(chat);
        await Until(() => device.Engine.TryPlace(chat.ChatId, out var info) && info is null, "группы нет");
        device.Td.DeleteByHand(reserve, [.. reserve.Messages.Where(message => cards.Contains(message.Name)).Select(message => message.Id)]);
        await device.Engine.Rescue(chat.ChatId);
        await Same(device, reserve);
        var fox = device.Item(reserve, "Лиса.jpg")!;
        Assert.Equal(("у реки", "Лисы"), (fox.Comment, device.Archive(reserve).Categories[fox.Category].Card.Name));
        // Прежняя правка этой карточки в запасной группе осталась, и новая должна её перевесить на любом устройстве.
        var second = await Second(device, reserve, 2);
        await Until(() => second.Item(reserve, "Лиса.jpg")?.Comment == "у реки", "новая карточка перевесила прежнюю");
        Assert.NotNull(second.Item(reserve, "Прыжок.mp4"));
    }

    [Fact]
    public async Task Several_insured_groups_do_not_hinder_each_other()
    {
        var (device, chat) = await Insured("Лиса.jpg");
        var other = Cloud.AddChat("Второй архив");
        await device.Connect(other);
        await Pack(device, other, Source("Кот.jpg"));
        await Sent(device);
        await Until(() => device.Archive(other).IsComplete, "вторая группа просмотрена");
        await device.Engine.Insure(other.ChatId);
        foreach (var (group, name) in new[] { (chat, "Пёс.jpg"), (other, "Котёнок.jpg"), (chat, "Волк.jpg"), (other, "Рысь.jpg") }) await Pack(device, group, Source(name));
        await Same(device, chat);
        await Same(device, other);
        // И удалённое возвращается в обе.
        var before = (Names(chat).ToList(), Names(other).ToList());
        foreach (var group in new[] { chat, other }) device.Td.DeleteByHand(group, [.. group.Messages.Select(message => message.Id)]);
        await Until(() => Names(chat).SequenceEqual(before.Item1) && Names(other).SequenceEqual(before.Item2), "вернулось в обе группы");
        await Same(device, chat);
        await Same(device, other);
    }

    [Fact]
    public async Task An_edit_made_elsewhere_does_not_fight_with_a_deletion()
    {
        var (device, chat) = await Insured("Лиса.jpg", "Прыжок.mp4");
        var second = await Second(device, chat, 2);
        var reserve = ReserveOf(device, chat);
        var fox = device.Item(chat, "Лиса.jpg")!;
        var edited = false;
        device.Td.Override = request =>
        {
            if (request.Type() != "deleteMessages" || request.Long("chat_id") != chat.ChatId || edited) return null;
            // Удаление уже началось, а второе устройство успело исправить тот же материал и скопировать карточку в запасную группу.
            edited = true;
            var count = reserve.Messages.Count;
            second.Engine.Edit(chat.ChatId, fox.Id, card => card with { Comment = "у реки" }).Wait(TimeSpan.FromSeconds(10));
            SpinWait.SpinUntil(() => reserve.Messages.Count > count, TimeSpan.FromSeconds(10));
            return null;
        };
        await device.Engine.Erase(chat.ChatId, fox);
        foreach (var known in new[] { device, second }) await Until(() => known.Archive(chat).Items.Count == 1, "удалено на обоих устройствах");
        await Until(() => Names(chat).SequenceEqual(Names(reserve)), "и в обеих группах");
        // Раньше карточка возвращалась и снова стиралась без конца.
        var copied = device.Td.RequestsOf("forwardMessages").Count + second.Td.RequestsOf("forwardMessages").Count;
        await Task.Delay(2500);
        Assert.Equal(copied, device.Td.RequestsOf("forwardMessages").Count + second.Td.RequestsOf("forwardMessages").Count);
        Assert.Equal(["Прыжок.mp4"], device.Archive(chat).Items.Values.Select(held => held.Card.Name));
        Assert.Equal(3, chat.Messages.Count);
        await Same(device, chat);
    }

    [Fact]
    public async Task Second_copies_in_the_reserve_do_not_stay()
    {
        var (device, chat) = await Insured("Лиса.jpg", "Прыжок.mp4");
        var second = await Second(device, chat, 2);
        var reserve = ReserveOf(device, chat);
        // Второе устройство скопировало то же самое ещё раз, и в ту же минуту материал удаляют.
        var copied = await second.Engine.Depot.Copy(chat.ChatId, [.. chat.Messages.Select(message => message.Id)], reserve.ChatId, CancellationToken.None);
        Assert.Equal(chat.Messages.Count, copied.Files.Count);
        await device.Engine.Erase(chat.ChatId, device.Item(chat, "Лиса.jpg")!);
        await Until(() => Names(chat).SequenceEqual(Names(reserve)), "вторых копий нет");
        await Task.Delay(1500);
        Assert.Equal(["Прыжок.mp4"], device.Archive(chat).Items.Values.Select(held => held.Card.Name));
        await Same(device, chat);
    }

    [Fact]
    public async Task Deletion_does_not_wait_until_the_whole_archive_is_copied()
    {
        var (device, chat) = await NewArchive();
        for (var i = 0; i < 110; i++) await Pack(device, chat, Source($"Снимок {i}.jpg", 1000));
        await Sent(device);
        await Until(() => device.Archive(chat) is { IsComplete: true, Files.Count: 220 }, "группа просмотрена");
        var portions = 0;
        using var erased = new ManualResetEventSlim();
        device.Td.Override = request =>
        {
            // Вторая порция уходит, только когда удаление закончилось. Если оно ждёт конца копирования, этого не случится.
            if (request.Type() == "forwardMessages" && Interlocked.Increment(ref portions) == 2) erased.Wait(TimeSpan.FromSeconds(10));
            return null;
        };
        await device.Engine.Insure(chat.ChatId);
        await Until(() => portions > 0, "копирование началось");
        await device.Engine.Erase(chat.ChatId, device.Item(chat, "Снимок 7.jpg")!).WaitAsync(TimeSpan.FromSeconds(8));
        erased.Set();
        await Same(device, chat);
        Assert.Equal(109, device.Archive(chat).Items.Count);
    }

    [Fact]
    public async Task If_the_archive_was_locked_meanwhile_nothing_is_deleted()
    {
        var (device, chat) = await Insured("Лиса.jpg");
        var count = chat.Messages.Count;
        device.Engine.Lock();
        var isErased = false;
        await Assert.ThrowsAsync<TdError>(() => device.Engine.Reserve.Forget(chat.ChatId, [.. chat.Messages.Select(message => message.Name)], () =>
        {
            isErased = true;
            return Task.CompletedTask;
        }));
        Assert.False(isErased);
        Assert.True(device.Engine.Keys.Unlock(Device.Password));
        await Until(() => device.Engine.Catalog.Find(chat.ChatId) is { Items.Count: 1 }, "материал на месте");
        Assert.Equal(count, chat.Messages.Count);
        await Same(device, chat);
    }

    [Fact]
    public async Task When_telegram_asks_to_wait_copying_waits()
    {
        var (device, chat) = await Insured("Лиса.jpg");
        Cloud.CopyRefusal = (429, "Too Many Requests: retry after 20");
        await Pack(device, chat, Source("Пёс.jpg"));
        await Sent(device);
        await Until(() => device.Engine.Reserve.ViewOf(chat.ChatId).Trouble is { Reason: RefusalReason.Busy }, "просят подождать");
        var asked = device.Td.RequestsOf("forwardMessages").Count;
        device.Engine.Reserve.Wake();
        await Task.Delay(200);
        Assert.Equal(asked, device.Td.RequestsOf("forwardMessages").Count);
        Cloud.CopyRefusal = null;
        await Same(device, chat);
    }

    [Fact]
    public async Task Insurance_can_be_turned_off()
    {
        var (device, chat) = await Insured("Лиса.jpg");
        var reserve = ReserveOf(device, chat);
        device.Engine.Uninsure(chat.ChatId);
        Assert.Equal(0, device.Archive(chat).ReserveId);
        await Sent(device);
        var count = reserve.Messages.Count;
        device.Td.DeleteByHand(chat, MessagesOf(chat, device.Archive(chat), device.Item(chat, "Лиса.jpg")!));
        await Until(() => device.Archive(chat).Items.IsEmpty, "удалено");
        await Task.Delay(1500);
        Assert.Empty(device.Archive(chat).Items);
        Assert.Equal(count, reserve.Messages.Count);
    }
}
