using System.Windows;
using System.Windows.Controls;
using System.Windows.Documents;
using MediaSafe.Vault;

namespace MediaSafe.Ui;

/// <summary>Текст сообщения, в котором ссылки можно нажимать, как в Telegram.</summary>
public static class Linked
{
    public static readonly DependencyProperty TextProperty = DependencyProperty.RegisterAttached("Text", typeof(string), typeof(Linked), new PropertyMetadata("", (at, change) => Fill((TextBlock)at, (string)change.NewValue ?? "")));

    /// <summary>Место в конце последней строки: туда встанет время.</summary>
    public static readonly DependencyProperty TailProperty = DependencyProperty.RegisterAttached("Tail", typeof(double), typeof(Linked), new PropertyMetadata(0.0, (at, _) => Fill((TextBlock)at, GetText(at))));

    public static string GetText(DependencyObject at) => (string)at.GetValue(TextProperty);
    public static void SetText(DependencyObject at, string value) => at.SetValue(TextProperty, value);
    public static double GetTail(DependencyObject at) => (double)at.GetValue(TailProperty);
    public static void SetTail(DependencyObject at, double value) => at.SetValue(TailProperty, value);

    private static void Fill(TextBlock block, string text)
    {
        block.Inlines.Clear();
        var from = 0;
        foreach (var address in Addresses.In(text))
        {
            if (address.Start > from) block.Inlines.Add(new Run(text[from..address.Start]));
            var link = new Hyperlink(new Run(text.Substring(address.Start, address.Length))) { ToolTip = address.Url, Focusable = false };
            link.Click += (_, _) => Links.Site(address.Url);
            block.Inlines.Add(link);
            from = address.Start + address.Length;
        }
        if (from < text.Length || from == 0) block.Inlines.Add(new Run(text[from..]));
        if (GetTail(block) is > 0 and var tail) block.Inlines.Add(new InlineUIContainer(new Border { Width = tail, Height = 1 }));
    }
}
