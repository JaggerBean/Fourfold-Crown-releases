package table;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

import java.util.*;
import java.util.function.Predicate;

/**
 * Notices when a player has every piece of a known combo in place, before they start it.
 * The combos in each deck are looked up on Commander Spellbook by whoever runs the match, and handed over with the "combo" command.
 */
final class Combos {
    /** Between the parts of a list, and between the fields of one part. Neither ever appears in a card's name. */
    private static final String PART = "\u0001", FIELD = "\u0002";
    private static final Map<Character, ZoneType> ZONES = Map.of('B', ZoneType.Battlefield, 'H', ZoneType.Hand, 'G', ZoneType.Graveyard, 'E', ZoneType.Exile, 'C', ZoneType.Command, 'L', ZoneType.Library, 'S', ZoneType.Stack);

    /** One card, or one kind of card, and where it has to be. */
    private record Piece(String name, Predicate<Card> kind, String zones, int count, boolean leader) { }
    private record Combo(String id, List<Piece> pieces, Set<String> names, String title, String makes, String json) { }

    /** A combo someone has in place right now. The number tells windows which ones are new. Zero means it was never worth announcing. */
    private static final class Ready {
        final Player player;
        final Combo combo;
        boolean secret;
        int number;

        Ready(Player player, Combo combo) {
            this.player = player;
            this.combo = combo;
        }
    }

    private final Map<String, Combo> known = new LinkedHashMap<>();
    private final Map<String, Ready> ready = new LinkedHashMap<>();
    /** The turn each one was last announced in, so a card that blinks out and back doesn't announce it again. */
    private final Map<String, Integer> told = new HashMap<>();
    private int numbers;
    // The rules engine, not a timer, decides who may respond. A new stack
    // item (including a response) starts a new round of priority.
    private record Threat(int player, Combo combo, boolean pending) { }
    private Threat threat;
    private int top = -1, round, turn;
    private forge.game.phase.PhaseType phase;
    private final List<Integer> order = new ArrayList<>();
    private volatile int deciding;
    private String response = "";

    boolean responding(int player) { return player != 0 && deciding == player && !Table.over; }

    synchronized void clearResponse() {
        threat = null;
        order.clear();
        response = "";
        deciding = 0;
    }

    /** id, cards, kinds of cards, what it makes, and the details for the window. */
    synchronized void add(String[] w) {
        if (w.length < 6 || known.size() >= 400 || known.containsKey(w[1])) return;
        List<Piece> pieces = new ArrayList<>();
        Set<String> names = new HashSet<>();
        StringJoiner title = new StringJoiner(" + ");
        for (String part : w[2].split(PART)) {
            String[] f = part.split(FIELD, -1);
            if (f.length != 4 || f[0].isBlank() || !f[2].matches("[1-9][0-9]?")) return;
            String name = Index.plain(f[0]);
            pieces.add(new Piece(name, null, f[1], Integer.parseInt(f[2]), f[3].equals("1")));
            names.add(name);
            title.add(f[0].split(" // ")[0]);
        }
        if (!w[3].isEmpty()) for (String part : w[3].split(PART)) {
            String[] f = part.split(FIELD, -1);
            if (f.length != 3 || !f[2].matches("[1-9][0-9]?")) return;
            Predicate<Card> kind = new Query(f[0]).read();
            // Some descriptions can't be judged from here. Saying nothing is better than a false alarm.
            if (kind == null) return;
            pieces.add(new Piece(null, kind, f[1], Integer.parseInt(f[2]), false));
        }
        known.put(w[1], new Combo(w[1], pieces, names, title.toString(), w[4], w[5]));
    }

    /** Every board is read many times, so names are only simplified once. */
    private static final Map<String, String> PLAIN = new java.util.concurrent.ConcurrentHashMap<>();

    private static boolean called(Card c, String name) {
        if (PLAIN.computeIfAbsent(c.getName(), Index::plain).equals(name)) return true;
        return c.getPaperCard() != null && !c.isCloned() && PLAIN.computeIfAbsent(c.getPaperCard().getName(), Index::plain).equals(name);
    }

    private static boolean matches(Card c, Combo combo, Piece piece) {
        if (c == null || c.isFaceDown() || c.isPhasedOut() || piece.leader && !c.isCommander()) return false;
        return piece.name != null ? called(c, piece.name)
            : combo.names.stream().noneMatch(name -> called(c, name)) && piece.kind.test(c);
    }

    private static int count(Player p, Combo combo, Piece piece, boolean open) {
        int n = 0;
        for (char z : piece.zones.toCharArray()) {
            // What is in a hand or a library is nobody else's business.
            if (!ZONES.containsKey(z) || open && (z == 'H' || z == 'L')) continue;
            for (Card c : z == 'B' ? p.getCardsIn(ZoneType.Battlefield) : p.getCardsIn(ZONES.get(z))) {
                if (matches(c, combo, piece)) n++;
            }
        }
        return n;
    }

    // Anticipate the last permanent while opponents can still counter it.
    // Never infer a missing piece from a player's hand, library or face-down cards.
    private Threat incoming(forge.game.spellability.SpellAbilityStackInstance item) {
        Player p = item.getActivatingPlayer();
        var sa = item.getSpellAbility();
        Card source = sa.getHostCard();
        if (p == null || source == null || source.isFaceDown()) return null;
        if (sa.isSpell() && source.isPermanent()) {
            for (Combo combo : known.values()) {
                if (combo.pieces.stream().noneMatch(piece -> piece.zones.contains("B") && matches(source, combo, piece))) continue;
                boolean fills = false;
                for (Piece piece : combo.pieces) {
                    int have = count(p, combo, piece, true);
                    if (have >= piece.count) continue;
                    if (fills || have != piece.count - 1 || !piece.zones.contains("B") || !matches(source, combo, piece)) {
                        fills = false;
                        break;
                    }
                    fills = true;
                }
                if (fills) return new Threat(p.getId()+1, combo, true);
            }
        }
        for (Ready r : ready.values()) {
            if (!r.secret && r.player == p && r.combo.pieces.stream().anyMatch(piece -> matches(source, r.combo, piece)))
                return new Threat(p.getId()+1, r.combo, false);
        }
        return null;
    }

    private void priority(Game game, Threat newlyReady) {
        var handler = game.getPhaseHandler();
        var player = handler.getPriorityPlayer();
        if (player == null || player.hasLost()) { clearResponse(); return; }
        int id = player.getId()+1;
        var stack = game.getStack();
        int next = stack.isEmpty() ? -1 : stack.peek().getId();
        boolean changed = turn != handler.getTurn() || phase != handler.getPhase();
        boolean fresh = changed || next != top || order.isEmpty() || newlyReady != null;
        if (fresh) {
            // Keep the pause through counterplay on top of a threatened spell.
            // Do not carry it to an unrelated phase or an emptied stack.
            Threat current = newlyReady;
            for (var item : stack) {
                if (current != null) break;
                current = incoming(item);
            }
            // A removal spell cast during the post-assembly window deserves
            // the same ordered responses. Stop as soon as the combo breaks.
            if (current == null && !changed && next != -1 && threat != null && !threat.pending) {
                Ready r = ready.get((threat.player - 1) + ":" + threat.combo.id);
                if (r != null && !r.secret) current = threat;
            }
            clearResponse();
            turn = handler.getTurn();
            phase = handler.getPhase();
            top = next;
            if (current == null) return;
            threat = current;
            round++;
            Player p = player;
            do {
                if (!p.hasLost()) order.add(p.getId()+1);
                p = game.getNextPlayerAfter(p);
            } while (p != null && p != player && order.size() < game.getPlayers().size());
        }
        if (threat == null) return;
        deciding = id;
        response = ",\"combo_response\":{\"player\":" + threat.player + ",\"title\":" + Look.q(threat.combo.title)
            + ",\"pending\":" + threat.pending + ",\"round\":" + round + ",\"priority\":" + id + ",\"order\":" + order + "}";
        for (Seat s : Table.seats) if (s.who() == id) s.interruptPass();
    }

    /** Looks at every board while the game stands still. True when the whole table has something new to see. */
    synchronized boolean check(Game game) {
        if (known.isEmpty() || game.isGameOver()) return false;
        int turn = game.getPhaseHandler().getTurn();
        Threat news = null;
        Set<String> still = new HashSet<>();
        for (Player p : game.getPlayers()) {
            // Most combos miss their first card, so that settles it quickly.
            for (Combo combo : known.values()) {
                boolean full = true, open = true;
                for (Piece piece : combo.pieces) {
                    if (count(p, combo, piece, false) < piece.count) {
                        full = false;
                        break;
                    }
                    if (open && count(p, combo, piece, true) < piece.count) open = false;
                }
                if (!full) continue;
                String key = p.getId() + ":" + combo.id;
                still.add(key);
                Ready r = ready.get(key);
                boolean secret = !open;
                if (r != null && r.secret == secret) continue;
                boolean opened = r != null;
                if (r == null) ready.put(key, r = new Ready(p, combo));
                r.secret = secret;
                r.number = 0;
                final Ready mine = r;
                // Another card that does the same job isn't news.
                boolean same = ready.values().stream().anyMatch(o -> o != mine && o.player == p && o.secret == mine.secret && o.number > 0 && o.combo.makes.equals(combo.makes) && still.contains(p.getId() + ":" + o.combo.id));
                // Reassembling the same combo can suppress duplicate log entries,
                // but the table must still be allowed to respond.
                if (open && news == null) news = new Threat(p.getId()+1, combo, false);
                if (same || !opened && told.getOrDefault(key, -1) == turn) continue;
                told.put(key, turn);
                r.number = ++numbers;
                if (open) Table.story.note(p.getName() + " has a combo in place: " + combo.title);
            }
        }
        ready.keySet().retainAll(still);
        priority(game, news);
        return news != null;
    }

    /** The combos this seat may know about, with details for those it hasn't heard of yet. */
    synchronized String json(int me, Set<String> heard) {
        String window = Table.over ? "" : response;
        if (ready.isEmpty()) return window;
        StringJoiner list = new StringJoiner(",", "[", "]"), lore = new StringJoiner(",", "{", "}");
        for (Ready r : ready.values()) {
            int player = r.player.getId() + 1;
            if (r.secret && player != me) continue;
            list.add("{\"player\":" + player + ",\"id\":" + Look.q(r.combo.id) + ",\"n\":" + r.number + (r.secret ? ",\"secret\":true" : "") + "}");
            if (heard.add("combo " + r.combo.id)) lore.add(Look.q(r.combo.id) + ":" + r.combo.json);
        }
        return window + ",\"combos\":" + list + ",\"lore\":" + lore;
    }

    /**
     * Reads the simple card searches that describe a kind of card, such as "t:creature kw:persist (mv<=3 or pow>4)".
     * Anything it doesn't know makes the whole search unreadable.
     */
    private static final class Query {
        private final List<String> words = new ArrayList<>();
        private int at;
        private boolean lost;

        Query(String text) {
            var found = java.util.regex.Pattern.compile("-?!?\"[^\"]*\"|\\(|\\)|-\\(|[^\\s()]+").matcher(text);
            while (found.find()) words.add(found.group());
        }

        Predicate<Card> read() {
            Predicate<Card> all = words.isEmpty() ? null : either();
            return lost || at < words.size() ? null : all;
        }

        private Predicate<Card> either() {
            Predicate<Card> p = both();
            while (at < words.size() && words.get(at).equalsIgnoreCase("or")) {
                at++;
                p = p.or(both());
            }
            return p;
        }

        private Predicate<Card> both() {
            Predicate<Card> p = c -> true;
            while (at < words.size() && !lost && !words.get(at).equals(")") && !words.get(at).equalsIgnoreCase("or")) p = p.and(one());
            return p;
        }

        private Predicate<Card> one() {
            String w = words.get(at++);
            if (w.equals("(") || w.equals("-(")) {
                Predicate<Card> p = either();
                if (at < words.size()) at++;
                else lost = true;
                return w.equals("(") ? p : p.negate();
            }
            boolean not = w.startsWith("-");
            if (not) w = w.substring(1);
            Predicate<Card> p = term(w);
            return not ? p.negate() : p;
        }

        private Predicate<Card> term(String w) {
            if (w.startsWith("!\"")) {
                String name = Index.plain(w.substring(2, w.length() - 1));
                return c -> called(c, name);
            }
            var m = java.util.regex.Pattern.compile("(\\w+)(:|<=|>=|=|<|>)([\\w'+-]+)").matcher(w.replace("\"", ""));
            if (!m.matches()) return unknown();
            String op = m.group(2), value = m.group(3);
            switch (m.group(1).toLowerCase()) {
                case "t", "type" -> {
                    String type = value.substring(0, 1).toUpperCase() + value.substring(1).toLowerCase();
                    return c -> c.getType().hasStringType(type);
                }
                case "kw", "keyword" -> {
                    var word = forge.game.keyword.Keyword.smartValueOf(value.substring(0, 1).toUpperCase() + value.substring(1).toLowerCase());
                    return word == forge.game.keyword.Keyword.UNDEFINED ? unknown() : c -> c.hasKeyword(word);
                }
                case "mv", "cmc" -> { return number(op, value, Card::getCMC); }
                case "pow", "power" -> { return number(op, value, Card::getNetPower); }
                case "tou", "toughness" -> { return number(op, value, Card::getNetToughness); }
                default -> { return unknown(); }
            }
        }

        private Predicate<Card> number(String op, String value, java.util.function.ToIntFunction<Card> of) {
            int n;
            try {
                n = Integer.parseInt(value);
            } catch (NumberFormatException words) {
                return unknown();
            }
            return c -> {
                int have = of.applyAsInt(c);
                return switch (op) {
                    case "<=" -> have <= n;
                    case ">=" -> have >= n;
                    case "<" -> have < n;
                    case ">" -> have > n;
                    default -> have == n;
                };
            };
        }

        private Predicate<Card> unknown() {
            lost = true;
            return c -> false;
        }
    }
}
