using System.Collections.ObjectModel;
using System.Collections.Specialized;
using System.ComponentModel;

namespace MediaSafe.Ui;

/// <summary>Длинный список на экране. Умеет смениться целиком: окно тогда перестраивается один раз, а не на каждую строку.</summary>
public sealed class LongList<T> : ObservableCollection<T>
{
    public void Replace(IReadOnlyList<T> wanted)
    {
        CheckReentrancy();
        Items.Clear();
        foreach (var item in wanted) Items.Add(item);
        OnPropertyChanged(new PropertyChangedEventArgs(nameof(Count)));
        OnPropertyChanged(new PropertyChangedEventArgs("Item[]"));
        OnCollectionChanged(new NotifyCollectionChangedEventArgs(NotifyCollectionChangedAction.Reset));
    }
}

public static class Lists
{
    /// <summary>Столько строк ещё можно менять по одной, и этого не заметить.</summary>
    private const int Few = 200;

    /// <summary>
    /// Приводит список на экране к нужному виду, трогая только то, что изменилось.
    /// Так ничего не мигает и прокрутка остаётся на месте.
    /// </summary>
    /// <returns>Правда, если перемен оказалось много и длинный список сменился целиком: своё место в нём окно ищет заново.</returns>
    public static bool Become<T>(this ObservableCollection<T> shown, IReadOnlyList<T> wanted)
    {
        var left = new HashSet<T>(wanted);
        var known = new HashSet<T>(shown);
        if (shown is LongList<T> list && known.Count(item => !left.Contains(item)) + left.Count(item => !known.Contains(item)) > Few)
        {
            list.Replace(wanted);
            return true;
        }
        for (var i = shown.Count - 1; i >= 0; i--)
            if (!left.Contains(shown[i])) shown.RemoveAt(i);
        for (var i = 0; i < wanted.Count; i++)
        {
            if (i < shown.Count && Equals(shown[i], wanted[i])) continue;
            var at = -1;
            // Чего в списке не было, того незачем в нём и искать.
            if (known.Contains(wanted[i]))
                for (var j = i + 1; j < shown.Count && at < 0; j++)
                    if (Equals(shown[j], wanted[i])) at = j;
            if (at >= 0) shown.Move(at, i);
            else shown.Insert(i, wanted[i]);
        }
        while (shown.Count > wanted.Count) shown.RemoveAt(shown.Count - 1);
        return false;
    }
}
