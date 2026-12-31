using System.Windows.Controls;
using System.Windows.Documents;
using MediaSafe.Ui;
using MediaSafe.Vault;
using Section = MediaSafe.Storage.Section;

namespace MediaSafe.Tests;

/// <summary>Ссылки в сообщениях и подписях: что считать ссылкой, где её видно и куда она ведёт.</summary>
public sealed class LinksTests : LabTests
{
    [Theory]
    [InlineData("https://t.me/example", "https://t.me/example")]
    [InlineData("Канал о птицах! youtube.com/@EXAMPLE vk.com/example_channel", "https://youtube.com/@EXAMPLE", "https://vk.com/example_channel")]
    [InlineData("Смотри (https://ru.wikipedia.org/wiki/Лиса_(животное)).", "https://ru.wikipedia.org/wiki/Лиса_(животное)")]
    [InlineData("Сайт: http://example.org/a?b=1&c=2#d, а ещё www.example.com!", "http://example.org/a?b=1&c=2#d", "https://www.example.com")]
    [InlineData("«https://example.com/путь»", "https://example.com/путь")]
    [InlineData("Правительство.рф", "https://Правительство.рф")]
    [InlineData("https://192.168.0.1/admin", "https://192.168.0.1/admin")]
    // Это не ссылки: почта, конец предложения без пробела, имена файлов, версии и числа.
    [InlineData("Пишите на fox@example.com")]
    [InlineData("Лиса спит.Река течёт")]
    [InlineData("Видео.mp4 и Маршрут.pdf")]
    [InlineData("Версия 1.5.2 вышла 30.12.2026, 3.14")]
    [InlineData("Обычный текст без ничего")]
    [InlineData("https://")]
    [InlineData("")]
    public void Links_are_found_in_a_text(string text, params string[] expected)
    {
        var found = Addresses.In(text);
        Assert.Equal(expected, found.Select(address => address.Url));
        foreach (var address in found) Assert.EndsWith(text.Substring(address.Start, address.Length), address.Url);
    }

    [Fact]
    public void Trouble_with_a_long_text_does_not_hang() =>
        Assert.Empty(Addresses.In(string.Concat(Enumerable.Repeat("слово-", 3000)) + ". " + new string('a', 20_000) + "." + new string('b', 20_000)));

    [Fact]
    public async Task Links_open_from_the_message_and_from_the_panel()
    {
        var (device, chat) = await NewArchive();
        await WindowTests.OnScreen(async () =>
        {
            var foxes = device.Engine.AddCategory(chat.ChatId, "Лисы");
            var shell = new ShellModel(device.Engine, new Themes(device.Engine.Options, () => false), _ => { }, (_, _) => { });
            device.Engine.Write(chat.ChatId, "", "Канал про птиц: vk.com/example и https://www.youtube.com/@EXAMPLE.");
            device.Engine.Write(chat.ChatId, foxes, "https://example.org/fox");
            device.Engine.Write(chat.ChatId, "", "Просто заметка");
            shell.Refresh();
            Assert.Equal(["3 ссылки", "3 сообщения"], shell.Info.Rows.Select(row => row.Text));
            shell.ShowsInfo = true;
            shell.OpenGalleryCommand.Execute(Section.Links);
            var links = shell.Gallery.Rows.OfType<LinkRow>().ToList();
            Assert.Equal(("Ссылки", false), (shell.Gallery.Title, shell.Gallery.CanTile));
            Assert.Equal(["example.org", "vk.com", "youtube.com"], links.Select(link => link.Site).Order());
            Assert.Equal(["", "Канал про птиц: vk.com/example и https://www.youtube.com/@EXAMPLE."], links.Select(link => link.Around).Distinct().Order());
            shell.Place = shell.Places.OfType<CategoryRow>().First();
            Assert.Equal("https://example.org/fox", Assert.Single(shell.Gallery.Rows.OfType<LinkRow>()).Url);
            shell.Dispose();

            // В самом сообщении ссылка голубая, а в конце строки остаётся место для времени.
            var text = new TextBlock();
            Linked.SetText(text, "До vk.com/example после");
            Linked.SetTail(text, 62);
            Assert.Equal([typeof(Run), typeof(Hyperlink), typeof(Run), typeof(InlineUIContainer)], text.Inlines.Select(part => part.GetType()));
            Assert.Equal("https://vk.com/example", text.Inlines.OfType<Hyperlink>().Single().ToolTip);
            Linked.SetText(text, "Без ссылок");
            Assert.Equal([typeof(Run), typeof(InlineUIContainer)], text.Inlines.Select(part => part.GetType()));
            await Task.CompletedTask;
        });
    }
}
