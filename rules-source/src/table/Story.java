package table;

import forge.game.GameEntityView;
import forge.game.GameLogEntryType;
import forge.game.card.CardView;
import forge.game.event.*;
import forge.game.player.PlayerView;
import forge.game.spellability.StackItemView;
import forge.game.zone.ZoneType;

import java.util.*;
import java.util.regex.Pattern;

/**
 * The game log, in plain words. Small things that happen together, such as eight goblins dying, become one line.
 * Forge's own log describes a spell again after it has resolved, so its numbers can be wrong.
 */
final class Story {
    private static final int KEPT = 90;
    private static final Pattern NUMBERED = Pattern.compile(" \\(\\d+\\)");
    private final Deque<String> lines = new ArrayDeque<>();
    private int turn, owner;
    // What has happened since the last finished line.
    private final Map<String, Integer> made = new LinkedHashMap<>(), gone = new LinkedHashMap<>(), milled = new LinkedHashMap<>(), drawn = new LinkedHashMap<>(), fired = new LinkedHashMap<>();
    private final Map<PlayerView, int[]> life = new LinkedHashMap<>();
    private final Map<GameEntityView, Wound> wounds = new LinkedHashMap<>();
    private final Map<Integer, Integer> mulligans = new HashMap<>();
    private final Set<Integer> sacrificed = new HashSet<>(), out = new HashSet<>();

    /** What each player did, for the summary at the end: damage to players, spells, biggest hit with its card, and when and how they fell. */
    static final class Deeds {
        int damage, spells, most, fell;
        String with = "", how = "";

        Deeds copy() {
            Deeds d = new Deeds();
            d.damage = damage;
            d.spells = spells;
            d.most = most;
            d.fell = fell;
            d.with = with;
            d.how = how;
            return d;
        }
    }

    private final Map<Integer, Deeds> deeds = new TreeMap<>();

    private Deeds deeds(PlayerView p) { return deeds.computeIfAbsent(p.getId(), k -> new Deeds()); }

    private static Map<Integer, Deeds> copy(Map<Integer, Deeds> all) {
        Map<Integer, Deeds> out = new TreeMap<>();
        all.forEach((k, d) -> out.put(k, d.copy()));
        return out;
    }

    synchronized String summary() {
        StringJoiner j = new StringJoiner(",", "{", "}");
        deeds.forEach((id, d) -> j.add("\"" + (id + 1) + "\":{\"damage\":" + d.damage + ",\"spells\":" + d.spells + ",\"most\":" + d.most + ",\"with\":" + Look.q(d.with) + ",\"fell\":" + d.fell + ",\"how\":" + Look.q(d.how) + "}"));
        return j.toString();
    }

    private static final class Wound {
        final Set<String> from = new LinkedHashSet<>();
        int amount;
        boolean combat = true;
    }

    /** The log as it stood at one moment. */
    record Page(List<String> lines, int turn, int owner, Map<Integer, Integer> mulligans, Set<Integer> out, Map<Integer, Deeds> deeds) { }

    synchronized Page page() {
        settle();
        return new Page(List.copyOf(lines), turn, owner, Map.copyOf(mulligans), Set.copyOf(out), copy(deeds));
    }

    /** Goes back to an earlier page and says so. */
    synchronized void turn(Page page, String why) {
        for (Map<?, ?> waiting : List.of(made, gone, milled, drawn, fired, life, wounds)) waiting.clear();
        sacrificed.clear();
        lines.clear();
        lines.addAll(page.lines);
        turn = page.turn;
        owner = page.owner;
        mulligans.clear();
        mulligans.putAll(page.mulligans);
        out.clear();
        out.addAll(page.out);
        deeds.clear();
        deeds.putAll(copy(page.deeds));
        add(why);
    }

    synchronized void note(String text) { line(text); }

    synchronized int mulligans(PlayerView p) { return mulligans.getOrDefault(p.getId(), 0); }

    /** Newest first, each as [turn, whose turn, words]. */
    synchronized String json(int most) {
        StringJoiner j = new StringJoiner(",", "[", "]");
        int n = 0;
        for (String line : lines) {
            if (n++ >= most) break;
            j.add(line);
        }
        return j.toString();
    }

    private void add(String text) {
        lines.addFirst("[" + turn + "," + owner + "," + Look.q(NUMBERED.matcher(text).replaceAll("").trim()) + "]");
        if (lines.size() > KEPT) lines.removeLast();
    }

    private void line(String text) {
        settle();
        add(text);
    }

    /** Forgets the last line when what it tells was taken back. */
    synchronized void unsay(String who) {
        settle();
        String last = lines.peekFirst();
        if (last == null) return;
        for (String verb : new String[]{" casts ", " plays ", " uses "}) if (last.contains(",\"" + who + verb)) {
            lines.removeFirst();
            Table.rewind.unsay(who + verb);
            return;
        }
    }

    static String name(GameEntityView e) {
        if (e instanceof PlayerView p) return p.getName();
        if (!(e instanceof CardView c)) return "something";
        if (c.isFaceDown()) return "a face-down card";
        String title = c.getCurrentState().getName();
        return c.isToken() && !title.endsWith("Token") ? title + " token" : c.isToken() ? title.replace(" Token", " token") : title;
    }

    private static String article(String what) { return !what.isEmpty() && "AEIOU".indexOf(what.charAt(0)) >= 0 ? "an " : "a "; }

    private static String count(int n, String what) {
        if (n == 1) return what;
        return n + " " + (what.endsWith(" token") ? what + "s" : "× " + what);
    }

    private static String list(Collection<String> parts) {
        List<String> all = new ArrayList<>(parts);
        if (all.isEmpty()) return "";
        if (all.size() == 1) return all.get(0);
        return String.join(", ", all.subList(0, all.size() - 1)) + " and " + all.get(all.size() - 1);
    }

    /** Names with how often each comes up, so an army reads as "Krenko, Mob Boss and 18 Goblin tokens". */
    private static String summary(Iterable<CardView> cards) {
        Map<String, Integer> times = new LinkedHashMap<>();
        for (CardView c : cards) times.merge(name(c), 1, Integer::sum);
        List<String> parts = new ArrayList<>();
        times.forEach((what, n) -> parts.add(count(n, what)));
        return list(parts);
    }

    /** Writes down everything that has been waiting. */
    private void settle() {
        fired.forEach((what, n) -> add(what + (n == 1 ? " triggers" : " triggers " + n + " times")));
        fired.clear();
        made.forEach((key, n) -> add(key.substring(0, key.indexOf('\n')) + " makes " + (n == 1 ? article(key.substring(key.indexOf('\n') + 1)) : "") + count(n, key.substring(key.indexOf('\n') + 1))));
        made.clear();
        drawn.forEach((who, n) -> {
            if (n > 1) add(who + " draws " + n + " cards");
        });
        drawn.clear();
        milled.forEach((who, n) -> add(who + " mills " + (n == 1 ? "a card" : n + " cards")));
        milled.clear();
        for (var w : wounds.entrySet()) {
            Wound hit = w.getValue();
            String target = name(w.getKey()), left = "";
            if (w.getKey() instanceof PlayerView p && life.containsKey(p)) {
                int[] change = life.get(p);
                if (change[0] - change[1] == hit.amount) {
                    left = " (" + change[1] + " life)";
                    life.remove(p);
                }
            }
            if (hit.from.size() == 1) add(hit.from.iterator().next() + " deals " + hit.amount + " damage to " + target + left);
            else add(target + " takes " + hit.amount + (hit.combat ? " combat" : "") + " damage" + left);
        }
        wounds.clear();
        life.forEach((p, change) -> {
            int by = change[1] - change[0];
            if (by != 0) add(p.getName() + (by > 0 ? " gains " + by : " loses " + -by) + " life (" + change[1] + ")");
        });
        life.clear();
        gone.forEach((key, n) -> {
            String[] k = key.split("\n");
            add(count(n, k[0]) + " " + (n == 1 ? k[1] : k[2]));
        });
        gone.clear();
    }

    private static String targets(StackItemView item) {
        Set<String> found = new LinkedHashSet<>();
        for (StackItemView s = item; s != null; s = s.getSubInstance()) {
            if (s.getTargetCards() != null) for (CardView c : s.getTargetCards()) found.add(name(c));
            if (s.getTargetPlayers() != null) for (PlayerView p : s.getTargetPlayers()) found.add(p.getName());
            if (s.getTargetStackItems() != null) for (StackItemView t : s.getTargetStackItems()) if (t.getSourceCard() != null) found.add(name(t.getSourceCard()));
        }
        return found.isEmpty() ? "" : " on " + list(found);
    }

    private void moved(GameEventCardChangeZone e) {
        CardView c = e.card();
        if (c == null || e.to() == null) return;
        ZoneType from = e.from() == null ? null : e.from().zoneType(), to = e.to().zoneType();
        String who = e.to().player() == null ? "" : e.to().player().getName();
        if (to == ZoneType.Battlefield) {
            if (c.isToken() && from != ZoneType.Battlefield) made.merge((c.getController() == null ? who : c.getController().getName()) + "\n" + name(c), 1, Integer::sum);
        } else if (from == ZoneType.Battlefield) {
            String what = name(c);
            boolean gave = sacrificed.remove(c.getId());
            String[] words = to == ZoneType.Graveyard ? gave ? new String[]{"is sacrificed", "are sacrificed"} : c.getCurrentState().isCreature() ? new String[]{"dies", "die"} : new String[]{"goes to the graveyard", "go to the graveyard"}
                : to == ZoneType.Exile ? new String[]{"is exiled", "are exiled"} : to == ZoneType.Hand ? new String[]{"returns to hand", "return to hand"} : to == ZoneType.Library ? new String[]{"goes into the library", "go into the library"}
                : to == ZoneType.Command ? new String[]{"goes to the command zone", "go to the command zone"} : null;
            if (words != null) gone.merge(what + "\n" + words[0] + "\n" + words[1], 1, Integer::sum);
        } else if (from == ZoneType.Hand && to == ZoneType.Graveyard) gone.merge(name(c) + "\nis discarded\nare discarded", 1, Integer::sum);
        else if (from == ZoneType.Library && to == ZoneType.Graveyard) milled.merge(who, 1, Integer::sum);
        else if (from == ZoneType.Library && to == ZoneType.Hand && turn > 0) drawn.merge(who, 1, Integer::sum);
    }

    private static String looked(String who, String verb, int top, int rest, String place) {
        if (top + rest == 1) return who + " " + verb + "s 1 and " + (top == 1 ? "keeps it on top" : "puts it " + place);
        if (rest == 0) return who + " " + verb + "s " + top + " and keeps them on top";
        if (top == 0) return who + " " + verb + "s " + rest + " and puts them " + place;
        return who + " " + verb + "s " + (top + rest) + ": " + top + " on top, " + rest + " " + place;
    }

    synchronized void hear(GameEvent event) {
        var game = Table.match == null ? null : Table.match.getGame();
        int now = game == null || game.getPhaseHandler() == null ? turn : game.getPhaseHandler().getTurn();
        if (now != turn) {
            settle();
            turn = now;
            owner = game.getPhaseHandler().getPlayerTurn() == null ? 0 : game.getPhaseHandler().getPlayerTurn().getId() + 1;
        }
        if (event instanceof GameEventLandPlayed e) line(e.player().getName() + " plays " + name(e.land()));
        else if (event instanceof GameEventSpellAbilityCast e) {
            CardView host = e.sa().getHostCard();
            String who = e.si() == null || e.si().getActivatingPlayer() == null ? "" : e.si().getActivatingPlayer().getName(), at = e.si() == null ? "" : targets(e.si());
            if (e.sa().isSpell() && e.si() != null && e.si().getActivatingPlayer() != null) deeds(e.si().getActivatingPlayer()).spells++;
            if (e.sa().isSpell()) line(who + " casts " + name(host) + at);
            else if (e.si() != null && e.si().isTrigger()) {
                if (at.isEmpty()) {
                    if (fired.isEmpty()) settle();
                    fired.merge(name(host), 1, Integer::sum);
                } else line(name(host) + " triggers" + at);
            }
            else line(who + " uses " + name(host) + at);
        } else if (event instanceof GameEventSpellResolved e) {
            if (e.hasFizzled()) line(name(e.spell().getHostCard()) + " is countered");
        } else if (event instanceof GameEventCardChangeZone e) moved(e);
        else if (event instanceof GameEventCardSacrificed e) {
            if (e.card() != null) sacrificed.add(e.card().getId());
        } else if (event instanceof GameEventCardDamaged e) hurt(e.card(), e.source(), e.amount(), false);
        else if (event instanceof GameEventPlayerDamaged e) {
            hurt(e.target(), e.source(), e.amount(), e.combat());
            if (e.source() != null && e.source().getController() != null && !e.source().getController().equals(e.target())) {
                Deeds d = deeds(e.source().getController());
                d.damage += e.amount();
                if (e.amount() > d.most) {
                    d.most = e.amount();
                    d.with = name(e.source());
                }
            }
        }
        else if (event instanceof GameEventPlayerLivesChanged e) life.merge(e.player(), new int[]{e.oldLives(), e.newLives()}, (a, b) -> new int[]{a[0], b[1]});
        else if (event instanceof GameEventPlayerPoisoned e) line(e.receiver().getName() + " gets " + e.amount() + " poison counter" + (e.amount() == 1 ? "" : "s"));
        else if (event instanceof GameEventAttackersDeclared e) {
            settle();
            for (GameEntityView target : e.attackersMap().keySet()) {
                Collection<CardView> army = e.attackersMap().get(target);
                if (army != null && !army.isEmpty()) add(e.player().getName() + " attacks " + name(target) + " with " + summary(army));
            }
        } else if (event instanceof GameEventBlockersDeclared e) {
            settle();
            for (var side : e.blockers().values()) for (var pair : side.asMap().entrySet()) {
                List<CardView> guards = new ArrayList<>(pair.getValue());
                guards.removeIf(g -> g == null || g.equals(pair.getKey()));
                if (!guards.isEmpty()) add(summary(guards) + (guards.size() == 1 ? " blocks " : " block ") + name(pair.getKey()));
            }
        } else if (event instanceof GameEventScry e) line(looked(e.player().getName(), "scrie", e.toTop(), e.toBottom(), "on the bottom"));
        else if (event instanceof GameEventSurveil e) line(looked(e.player().getName(), "surveil", e.toLibrary(), e.toGraveyard(), "in the graveyard"));
        else if (event instanceof GameEventMulligan e) {
            mulligans.merge(e.player().getId(), 1, Integer::sum);
            line(e.player().getName() + " takes a mulligan");
        }
        else if (event instanceof GameEventCardModeChosen e) {
            if (e.log()) line((e.player() == null ? "" : e.player().getName() + " chooses for ") + e.cardName() + ": " + e.mode().replace("CARDNAME", e.cardName()).replace("NICKNAME", e.cardName()));
        } else if (event instanceof GameEventRollDie e) line("Rolled " + e.result() + " on a " + e.sides() + "-sided die");
        else if (event instanceof GameEventFlipCoin e) {
            if (!e.startingToss()) line("The coin lands " + (e.heads() ? "heads" : "tails"));
        } else if (event instanceof GameEventGameOutcome e) {
            for (String how : e.outcomeStrings()) {
                line(how);
                for (var p : game == null ? List.<forge.game.player.Player>of() : game.getRegisteredPlayers()) if (how.startsWith(p.getName() + " ")) {
                    Deeds d = deeds(p.getView());
                    d.how = how.substring(p.getName().length() + 1);
                    if (d.fell == 0 && p.hasLost()) d.fell = turn;
                }
            }
        } else if (event instanceof GameEventRandomLog e) line(e.message());
        else if (event instanceof GameEventAddLog e) {
            if (e.message() != null && e.type() != GameLogEntryType.PHASE && e.type() != GameLogEntryType.MANA && e.type() != GameLogEntryType.TURN)
                line((e.sourceCard() == null ? e.message() : e.message().replaceFirst("^(This \\w+|It) ", java.util.regex.Matcher.quoteReplacement(name(e.sourceCard())) + " ").replaceFirst("\\.$", "")).replaceAll("^(.*) has kept a hand of (\\d+) cards?$", "$1 keeps $2 cards"));
        }
    }

    private void hurt(GameEntityView target, CardView source, int amount, boolean combat) {
        if (target == null || amount <= 0) return;
        Wound w = wounds.computeIfAbsent(target, k -> new Wound());
        w.from.add(source == null ? "Something" : name(source));
        w.amount += amount;
        w.combat &= combat;
    }

    /** Called while the game stands still, so nothing stays unwritten for long. */
    synchronized void pause(Iterable<PlayerView> players) {
        settle();
        for (PlayerView p : players) if (p.getHasLost() && out.add(p.getId())) {
            add(p.getName() + " is out of the game");
            deeds(p).fell = turn;
        }
    }
}
