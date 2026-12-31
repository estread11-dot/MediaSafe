using MediaSafe.Vault;
using MediaSafe.Work;

namespace MediaSafe.Ui;

/// <summary>Вопросы об открытых видео. Задаются они и в ленте, и в настройках, и при закрытии программы.</summary>
internal static class TrustBoxes
{
    private const string Erased = "Сотрутся только открытые копии на этом компьютере, мимо Корзины. В архиве всё останется.";

    /// <summary>
    /// Доверяет видео. В первый раз сначала говорит, чем это грозит, а про целую группу или категорию спрашивает всегда:
    /// это может быть много места.
    /// </summary>
    public static void Trust(Engine engine, Action<DialogModel> ask, long chatId, IReadOnlyList<ItemCard> cards, bool isWhole)
    {
        if (cards.Count == 0) return;
        var trusted = engine.Trusted;
        var disk = (Path.GetPathRoot(Path.GetFullPath(trusted.Root)) ?? "").TrimEnd('\\');
        var (size, free) = (Words.Size(cards.Sum(card => card.Size)), Words.Size(trusted.Free()));
        if (trusted.Lacking(cards) > 0)
        {
            ask(new NoteModel("Не хватает места",
                $"{(isWhole ? $"{Words.Videos(cards.Count)}, вместе {size}" : $"Видео занимает {size}")}, а на диске {disk} свободно {free}.\n\nМожно выбрать другой диск: «Настройки», «Продвинутые настройки», «Открытые видео»."));
            return;
        }
        if (!isWhole && engine.Options.Current.TrustExplained)
        {
            trusted.Trust(chatId, cards);
            return;
        }
        ask(new QuestionModel(isWhole ? "Доверять всем видео?" : "Доверять этому видео?",
            (isWhole
                ? $"{Words.Videos(cards.Count)}, вместе {size}. На диске {disk} свободно {free}. Они скачаются целиком и лягут обычными, незашифрованными файлами в папку «{trusted.Root}». Открываться будут сразу, без ожидания."
                : $"Оно скачается целиком ({size}) и ляжет обычным, незашифрованным файлом в папку «{trusted.Root}». Открываться будет сразу, без ожидания.")
            + "\n\nТакой файл увидит любой, кто сядет за этот компьютер, и другие программы, даже когда архив заперт. Когда вы закроете МедиаСейф, он спросит, удалить ли открытое.",
            "Доверять", () =>
            {
                engine.Options.Update(options => options with { TrustExplained = true });
                trusted.Trust(chatId, cards);
                return Task.CompletedTask;
            }));
    }

    /// <summary>Стереть открытые файлы, но сначала спросить.</summary>
    /// <param name="engine">Программа без окна.</param>
    /// <param name="which">Какие.</param>
    public static DialogModel Erase(Engine engine, Func<TrustedVideo, bool> which)
    {
        var files = engine.Trusted.All.Where(video => which(video) && Trusted.IsHere(video)).ToList();
        if (files.Count == 0) return new NoteModel("Диск не подключён", "Открытые видео лежат на диске, которого сейчас нет. Подключите его и попробуйте ещё раз.");
        return new QuestionModel("Удалить открытые видео?", $"{Words.Videos(files.Count)}, {Words.Size(files.Sum(video => video.Size))}. {Erased}", "Удалить", () => Forget(engine, which));
    }

    /// <summary>Программу закрывают, а на диске лежит открытое.</summary>
    /// <param name="engine">Программа без окна.</param>
    /// <param name="unfinished">Что ещё не сделано. Пусто, если всё готово.</param>
    /// <param name="leave">Закрыть программу.</param>
    public static QuestionModel Leave(Engine engine, string unfinished, Action leave)
    {
        return new QuestionModel("Удалить открытые видео?",
            $"{Lying(engine)} Пока они открыты, их увидит любой, кто сядет за этот компьютер.{(unfinished.Length > 0 ? "\n\n" + unfinished : "")}",
            "Удалить и закрыть", async () =>
            {
                await Forget(engine, _ => true);
                leave();
            }, other: "Оставить", otherWork: () =>
            {
                engine.Trusted.Leave();
                leave();
                return Task.CompletedTask;
            });
    }

    /// <summary>В прошлый раз спросить не успели: компьютер выключился или программа исчезла внезапно.</summary>
    public static QuestionModel Left(Engine engine)
    {
        var question = new QuestionModel("Удалить открытые видео?",
            $"В прошлый раз программа закрылась раньше, чем успела спросить. {Lying(engine)}\n\n{Erased}",
            "Удалить", () => Forget(engine, _ => true), other: "Оставить", otherWork: () => Task.CompletedTask);
        question.Closed += engine.Trusted.Resume;
        return question;
    }

    private static string Lying(Engine engine)
    {
        var (count, size) = engine.Trusted.OnDisk;
        return $"Обычными файлами на этом компьютере {(count % 10 == 1 && count % 100 != 11 ? "лежит" : "лежат")} {Words.Videos(count)}, {Words.Size(size)}.";
    }

    /// <summary>Стирает то, о чём спросили. Видео на отключённом диске в вопросе не названы, и решать за пользователя о них нельзя.</summary>
    private static async Task Forget(Engine engine, Func<TrustedVideo, bool> which)
    {
        var here = engine.Trusted.All.Where(video => which(video) && Trusted.IsHere(video)).Select(video => video.Id).ToHashSet();
        // Кусок недокачанного видео мог остаться на отключённом диске. Он сотрётся, когда диск вернётся, и ждать этого незачем.
        var stuck = (await engine.Trusted.Forget(video => here.Contains(video.Id))).Where(one => one.Why != Erasing.Away).ToList();
        if (stuck.Count > 0) throw new IOException(Explain(stuck, "Закройте её и нажмите ещё раз."));
    }

    /// <summary>Почему файлы остались на месте.</summary>
    /// <param name="stuck">Какие и почему.</param>
    /// <param name="advice">Что делать, если файл держит другая программа.</param>
    public static string Explain(IReadOnlyList<(string Path, Erasing Why)> stuck, string advice)
    {
        var said = new List<string>();
        Say(Erasing.Busy, "открыт", "открыты", $" в другой программе. {advice}");
        Say(Erasing.Away, "лежит", "лежат", " на диске, которого сейчас нет. Когда вы его подключите, МедиаСейф всё сотрёт сам.");
        Say(Erasing.Changed, "изменён", "изменены", " другой программой, и МедиаСейф это не тронул. Если вам это не нужно, удалите сами: папка «" + Path.GetDirectoryName(stuck.FirstOrDefault(one => one.Why == Erasing.Changed).Path) + "».");
        return string.Join(' ', said);

        void Say(Erasing why, string one, string many, string rest)
        {
            var files = stuck.Where(file => file.Why == why).ToList();
            if (files.Count > 0) said.Add((files.Count == 1 ? $"Файл «{Path.GetFileName(files[0].Path)}» {one}" : $"{Words.Files(files.Count)} {many}") + rest);
        }
    }
}
