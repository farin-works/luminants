package org.luminants.client.ui.page;

import com.google.gson.JsonObject;
import io.wispforest.owo.ui.component.UIComponents;
import io.wispforest.owo.ui.container.FlowLayout;
import io.wispforest.owo.ui.container.UIContainers;
import io.wispforest.owo.ui.container.ScrollContainer;
import io.wispforest.owo.ui.core.*;
import net.minecraft.network.chat.Component;
import java.util.function.IntConsumer;
import java.util.function.Consumer;
import org.luminants.client.ui.theme.LobbyTheme;

import static org.luminants.client.ui.theme.LobbyTheme.*;
import static org.luminants.client.ui.page.LobbyData.*;

public final class LobbyPages {
    private LobbyPages() {}

    public static FlowLayout modes(JsonObject state, int width, Consumer<String> select) {
        var modes = column(Sizing.fixed(width), Sizing.fill(), 5);
        panel(modes, 8);
        modes.child(title("ДИСЦИПЛИНЫ"));
        String selected = string(state,"selectedMode",MODES.getFirst().id());
        for (var mode : MODES) {
            modes.child(button(mode.label(), mode.id().equals(selected), true, Sizing.fill(), 25,
                    () -> select.accept(mode.id())));
        }
        modes.child(label(string(object(state,"season"),"name","Сезон —"), MUTED));
        return modes;
    }

    public static FlowLayout play(JsonObject state, int width) {
        var body = row(Sizing.expand(), Sizing.fill(), 8);
        var identity = column(Sizing.expand(), Sizing.fill(), 5);
        identity.horizontalAlignment(HorizontalAlignment.CENTER);
        identity.id("lobby-player");
        var profile = object(state,"profile");
        identity.child(title(string(profile,"nickname","Игрок")));
        identity.child(label(modeName(string(state,"selectedMode",MODES.getFirst().id())), MUTED));
        body.child(identity);
        var stats = column(Sizing.fixed(Math.max(92,width)), Sizing.fill(), 6);
        panel(stats, 8);
        var rating = object(state,"currentRating");
        stats.child(label("РЕЙТИНГ РЕЖИМА", MUTED));
        stats.child(title(tier(rating)).color(Color.ofArgb(rankColor(rating))));
        stats.child(title(string(rating,"elo","—") + " Elo"));
        if ("Калибровка".equals(tier(rating))) {
            int games = Math.max(0,Math.min(10,number(rating,"matchesPlayed",0)));
            stats.child(label("Калибровка: " + games + " / 10", MUTED));
            var progress = row(Sizing.fill(),Sizing.fixed(3),0);
            progress.surface(Surface.flat(STROKE));
            var fill = UIComponents.box(Sizing.fill(games*10),Sizing.fill()).color(Color.ofArgb(ACCENT)).fill(true);
            progress.child(fill);
            stats.child(progress);
        }
        stat(stats,"Матчи",string(rating,"matchesPlayed","—"));
        stat(stats,"Победы",string(rating,"wins","—"));
        stat(stats,"Поражения",string(rating,"losses","—"));
        stat(stats,"Винрейт",winrate(rating));
        stats.child(label("Последние матчи",MUTED));
        var recent = items(object(state,"history"));
        if (recent.isEmpty()) stats.child(label("—", MUTED));
        for (int i=0;i<Math.min(recent.size(),5);i++) {
            if (!recent.get(i).isJsonObject()) continue;
            var id = string(recent.get(i).getAsJsonObject(),"result","—");
            stats.child(label(result(id), resultColor(id)));
        }
        var scroll = UIContainers.verticalScroll(Sizing.fixed(Math.max(92,width)),Sizing.fill(),stats);
        stats.sizing(Sizing.fill(),Sizing.content());
        scroll.scrollbarThiccness(3).scrollbar(ScrollContainer.Scrollbar.flat(Color.ofArgb(MUTED)));
        body.child(scroll);
        return body;
    }

    public static FlowLayout details(String page, JsonObject state, Runnable refresh, IntConsumer selectPage, Consumer<String> changeCountry,
                                     String countryDraft, Consumer<String> countryEdited) {
        var body = column(Sizing.expand(), Sizing.fill(), 6);
        panel(body,8);
        var heading = row(Sizing.fill(),Sizing.fixed(22),6);
        heading.child(title(switch(page) {case "PROFILE" -> "ПРОФИЛЬ"; case "RATING" -> "РЕЙТИНГ"; default -> "ИСТОРИЯ";}));
        heading.child(UIComponents.spacer());
        heading.child(button("Обновить",false,verified(state),Sizing.content(8),20,refresh));
        body.child(heading);
        var content = column(Sizing.fill(),Sizing.content(),5);
        switch(page) {
            case "PROFILE" -> profile(content,state,changeCountry,countryDraft,countryEdited);
            case "RATING" -> rating(content,state);
            default -> history(content,state);
        }
        var scroll = UIContainers.verticalScroll(Sizing.fill(),Sizing.expand(),content);
        scroll.scrollbarThiccness(3).scrollbar(ScrollContainer.Scrollbar.flat(Color.ofArgb(MUTED)));
        body.child(scroll);
        if ("RATING".equals(page)) {
            var pagination = row(Sizing.fill(),Sizing.fixed(21),5);
            int current = number(state,"leaderboardPage",0);
            var rows = items(object(state,"leaderboard"));
            int total = number(object(state,"leaderboard"),"total",-1);
            boolean ready = verified(state) && !"LOADING".equals(string(state,"leaderboardStatus",""));
            pagination.child(button("Назад",false,ready && current>0,Sizing.content(6),20,
                    () -> selectPage.accept(current-1)));
            pagination.child(label("Страница " + (current+1),MUTED));
            pagination.child(button("Далее",false,ready && current<1000 && (total<0?rows.size()==30:(current+1)*30<total),Sizing.content(6),20,
                    () -> selectPage.accept(current+1)));
            body.child(pagination);
        }
        return body;
    }

    private static void profile(FlowLayout content, JsonObject state, Consumer<String> changeCountry,
                                String countryDraft, Consumer<String> countryEdited) {
        var profile = object(state,"profile");
        content.child(title(string(profile,"nickname","Профиль недоступен")));
        content.child(label("Страна: " + string(profile,"countryCode","Не указана"),MUTED));
        content.child(label("Регистрация: " + date(string(profile,"createdAt","")),MUTED));
        content.child(label("ID игрока: " + string(profile,"playerId","—"),MUTED));
        var edit = row(Sizing.fill(),Sizing.fixed(22),4);
        edit.child(label("Код страны",MUTED));
        var field = UIComponents.textBox(Sizing.fixed(32),countryDraft);
        field.setMaxLength(2);
        field.setFilter(value -> value.matches("[A-Za-z]{0,2}"));
        field.onChanged().subscribe(countryEdited::accept);
        edit.child(field);
        edit.child(button("Сохранить",false,verified(state),Sizing.content(6),20,() -> {
            String value = field.getValue().toUpperCase(java.util.Locale.ROOT);
            if (value.matches("[A-Z]{2}")) changeCountry.accept(value);
        }));
        content.child(edit);
        content.child(title("РЕЙТИНГИ"));
        var ratings = items(object(state,"ratings"));
        if (ratings.isEmpty()) content.child(label(emptyMessage(state,"ratingsStatus","Рейтингов пока нет"),MUTED));
        else {
            tableRow(content,true,"Дисциплина","Elo","Тир","Винрейт");
            for (var element : ratings) if (element.isJsonObject()) {
                var r = element.getAsJsonObject();
                tableRowTier(content,2,rankColor(r),modeName(string(r,"modeId","—")),
                        string(r,"elo","—"),tier(r),winrate(r));
            }
        }
    }

    private static void rating(FlowLayout content, JsonObject state) {
        var rows = items(object(state,"leaderboard"));
        if (rows.isEmpty()) content.child(label(emptyMessage(state,"leaderboardStatus","Участников рейтинга пока нет"),MUTED));
        else {
            tableRow(content,true,"Место","Игрок","Elo","Тир","Победы","Винрейт");
            for (var element : rows) if (element.isJsonObject()) {
                var r = element.getAsJsonObject();
                tableRowTier(content,3,rankColor(r),string(r,"position",string(r,"rank","—")),
                        string(r,"nickname","—"),string(r,"elo","—"),tier(r),
                        string(r,"wins","—"),winrate(r));
            }
        }
    }

    private static void history(FlowLayout content, JsonObject state) {
        var rows = items(object(state,"history"));
        if (rows.isEmpty()) content.child(label(emptyMessage(state,"historyStatus","Матчей пока нет"),MUTED));
        else {
            tableRow(content,true,"Дата","Соперник","Результат","Elo до","Elo после","Δ Elo");
            for (var element : rows) if (element.isJsonObject()) {
                var r = element.getAsJsonObject();
                tableRow(content,false,date(string(r,"finishedAt",string(r,"startedAt",""))),
                        string(object(r,"opponent"),"nickname","—"),result(string(r,"result","—")),
                        string(r,"eloBefore","—"),string(r,"eloAfter","—"),string(r,"eloDelta","—"));
            }
        }
    }

    private static void tableRow(FlowLayout table, boolean header, String... cells) {
        tableRow(table,header,-1,FOREGROUND,cells);
    }

    private static void tableRowTier(FlowLayout table,int tierColumn,int tierColor,String... cells) {
        tableRow(table,false,tierColumn,tierColor,cells);
    }

    private static void tableRow(FlowLayout table, boolean header, int tierColumn, int tierColor, String... cells) {
        var row = row(Sizing.fill(),Sizing.content(),3);
        row.padding(Insets.of(4));
        row.surface(Surface.flat(header?0x35f3f5f8:0x26101014));
        for (int i=0;i<cells.length;i++) {
            var text = label(cells[i],header?MUTED:i==tierColumn?tierColor:FOREGROUND);
            text.horizontalSizing(Sizing.expand());
            text.verticalSizing(Sizing.content());
            row.child(text);
        }
        table.child(row);
    }

    private static int rankColor(JsonObject rating) {
        var tierInfo = object(rating,"tier");
        return LobbyTheme.rankColor(string(tierInfo,"name",""),number(rating,"elo",1000),
                bool(tierInfo,"calibrating",false) || number(rating,"matchesPlayed",10)<10);
    }

    private static void stat(FlowLayout target, String title, String value) {
        var row = row(Sizing.fill(),Sizing.content(),3);
        row.child(label(title,MUTED));
        row.child(UIComponents.spacer());
        row.child(label(value,FOREGROUND));
        target.child(row);
    }

    private static int resultColor(String id) {
        return switch(id) {case "WIN","TECHNICAL_WIN" -> SUCCESS; case "LOSS","TECHNICAL_LOSS" -> DANGER; default -> MUTED;};
    }
}
