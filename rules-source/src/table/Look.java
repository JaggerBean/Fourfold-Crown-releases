package table;

import com.google.common.collect.Multiset;
import forge.game.card.CardFaceView;
import forge.card.CardRules;
import forge.card.ColorSet;
import forge.card.ICardFace;
import forge.card.MagicColor;
import forge.game.GameEntityView;
import forge.game.GameView;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.card.CardView.CardStateView;
import forge.game.card.CounterEnumType;
import forge.game.card.CounterType;
import forge.game.combat.CombatView;
import forge.game.keyword.KeywordView;
import forge.game.phase.PhaseType;
import forge.game.player.PlayerView;
import forge.game.spellability.SpellAbilityView;
import forge.game.spellability.StackItemView;
import forge.game.zone.ZoneType;
import forge.item.PaperCard;
import forge.model.FModel;

import java.util.*;

/** Writes what one seat may see as JSON. Card details are sent once and then referred to by a short key. */
final class Look {
    static final int STACK = 1_000_000;
    private final Set<String> known;
    private final StringBuilder fresh = new StringBuilder();
    private final Seat seat;

    Look(Seat seat, Set<String> known) {
        this.seat = seat;
        this.known = known;
    }

    static String q(Object value) {
        if (value == null) return "\"\"";
        String s = value.toString();
        StringBuilder b = new StringBuilder(s.length() + 8).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> { }
                case '\t' -> b.append(' ');
                default -> {
                    if (c < 32) b.append(' ');
                    else b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }

    /** Zero always means "nothing", so every id is moved up by one. */
    static int id(GameEntityView e) { return e == null ? 0 : e.getId() + 1; }
    static int id(StackItemView s) { return s.getId() + STACK; }

    String facts() { return "\"facts\":{" + fresh + "}"; }

    private static String colors(ColorSet set) {
        StringJoiner j = new StringJoiner(",", "[", "]");
        if (set != null) for (MagicColor.Color c : set) if (c != MagicColor.Color.COLORLESS) j.add(q(MagicColor.toShortString(c.getColorMask())));
        return j.toString();
    }

    private static String stats(CardStateView s) {
        if (s.isCreature() || s.isVehicle()) return s.getPower() + "/" + s.getToughness();
        if (s.isPlaneswalker()) return "Loyalty " + s.getLoyalty();
        if (s.isBattle()) return "Defense " + s.getDefense();
        return "";
    }

    /** Power and toughness as printed, to show what has been changed. */
    private static String printed(String name) {
        try {
            CardRules rules = FModel.getMagicDb().getCommonCards().getRules(name, false);
            if (rules == null) return "";
            for (ICardFace f : rules.getAllFaces()) if (f.getName().equals(name) && f.getPower() != null) return f.getPower() + "/" + f.getToughness();
        } catch (RuntimeException unknown) {
            return "";
        }
        return "";
    }

    private static final java.util.regex.Pattern MADE = java.util.regex.Pattern.compile("_(\\d+)_(\\d+)(_|\\||$)");

    /** A token's own numbers, which its picture is named after. */
    private static String minted(CardStateView s) {
        String key = s.getTrackableImageKey();
        var found = MADE.matcher(key == null ? "" : key);
        return found.find() ? found.group(1) + "/" + found.group(2) : "";
    }

    /** What a token can do by itself, from the name of its picture: "r_1_1_goblin_haste" gives "haste". Other cards give nothing. */
    private static String gift(CardStateView s) {
        String key = s.getTrackableImageKey();
        if (s.getCard() == null || !s.getCard().isToken() || key == null) return "";
        var found = MADE.matcher(key);
        if (!found.find()) return "";
        String rest = key.substring(found.end(2)).split("\\|")[0].replaceFirst("^_", ""), title = Index.plain(s.getName().replace(" Token", ""));
        for (String word : rest.split("_")) if (title.startsWith(word)) {
            title = title.substring(word.length());
            rest = rest.length() > word.length() ? rest.substring(word.length() + 1) : "";
        } else break;
        return ",\"mint\":" + q(rest.replace('_', ' '));
    }

    private static String face(CardStateView s) {
        String cost = s.getManaCost() == null || s.getManaCost().isNoCost() ? "" : s.getManaCost().toString();
        String text = s.getOracleText();
        if (text == null || text.isEmpty()) text = s.getAbilityText();
        return "{\"name\":" + q(s.getName()) + ",\"cost\":" + q(cost) + ",\"type\":" + q(s.getType()) + ",\"stats\":" + q(stats(s)) + ",\"base\":" + q(!s.isCreature() ? "" : s.getCard() != null && s.getCard().isToken() && !minted(s).isEmpty() ? minted(s) : printed(s.getName())) + ",\"text\":" + q(text.replace("\\n", "\n")) + gift(s) + "}";
    }

    private String details(CardView c, CardStateView s) {
        StringJoiner faces = new StringJoiner(",", "[", "]").add(face(s));
        if (c.isSplitCard() && c.hasRightSplitState() && !s.getName().contains(" // ")) faces.add(face(c.getRightSplitState()));
        else if (c.hasAlternateState() && c.getAlternateState() != null && !c.isFaceDown()) faces.add(face(c.getAlternateState()));
        StringJoiner words = new StringJoiner(",", "[", "]");
        StringJoiner notes = new StringJoiner(",", "{", "}");
        Set<String> seen = new HashSet<>();
        if (s.getKeywords() != null) for (KeywordView k : s.getKeywords()) {
            String title = k.title();
            if (title == null || title.isEmpty() || !seen.add(title)) continue;
            words.add(q(title));
            if (k.reminderText() != null && !k.reminderText().isEmpty()) notes.add(q(title) + ":" + q(k.reminderText()));
        }
        int value = s.getManaCost() == null ? 0 : Math.max(0, s.getManaCost().getCMC());
        return "{\"name\":" + q(s.getName()) + ",\"faces\":" + faces + ",\"keywords\":" + words + ",\"notes\":" + notes + ",\"colors\":" + colors(s.getColors())
            + ",\"type\":" + q(s.getType()) + ",\"mv\":" + value + ",\"set\":" + q(s.getSetCode()) + ",\"number\":\"\"}";
    }

    private String fact(CardView c, CardStateView s) {
        String body = details(c, s);
        String key = Integer.toString(body.hashCode(), 36) + Integer.toString(body.length(), 36);
        if (known.add(key)) fresh.append(fresh.isEmpty() ? "" : ",").append(q(key)).append(':').append(body);
        return key;
    }

    String card(CardView c) { return card(c, id(c), ""); }

    String card(CardView c, int uid, String more) {
        if (!seat.mayView(c)) return "{\"id\":" + uid + ",\"title\":\"\",\"hidden\":true,\"token\":false,\"tapped\":" + c.isTapped() + ",\"counters\":0" + more + "}";
        CardStateView s = c.getCurrentState();
        // Someone else's face-down card shows its back. Your own can be read.
        boolean masked = c.isFaceDown() && c.isInZone(EnumSet.of(ZoneType.Battlefield, ZoneType.Exile, ZoneType.Stack));
        StringBuilder b = new StringBuilder("{\"id\":" + uid + ",\"title\":" + q(s.getName()) + ",\"f\":" + q(fact(c, s)) + ",\"token\":" + c.isToken() + ",\"tapped\":" + c.isTapped());
        if (masked) b.append(",\"masked\":true");
        int plus = 0;
        StringJoiner marks = new StringJoiner(",", "[", "]");
        Multiset<CounterType> counters = c.getCounters();
        if (counters != null) for (CounterType t : counters.elementSet()) {
            int n = counters.count(t);
            if (t == CounterEnumType.P1P1) plus += n;
            else if (t == CounterEnumType.M1M1) plus -= n;
            else if (t != CounterEnumType.LOYALTY && t != CounterEnumType.DEFENSE) marks.add("[" + q(t.getName().toLowerCase()) + "," + n + "]");
        }
        b.append(",\"counters\":").append(plus);
        if (marks.length() > 2) b.append(",\"marks\":").append(marks);
        if (c.isCommander()) {
            b.append(",\"commander\":true");
            if (c.getOwner() != null) b.append(",\"casts\":").append(c.getOwner().getCommanderCast(c));
        }
        if (c.isInZone(EnumSet.of(ZoneType.Battlefield))) {
            if (c.isSick() && s.isCreature()) b.append(",\"sick\":true");
            if (c.getDamage() > 0) b.append(",\"damage\":").append(c.getDamage());
            GameEntityView host = c.getEntityAttachedTo();
            if (host != null) b.append(",\"on\":").append(host instanceof PlayerView ? -id(host) : id(host));
            StringJoiner told = new StringJoiner(", ");
            if (c.getChosenType() != null && !c.getChosenType().isEmpty()) told.add(c.getChosenType());
            if (c.getChosenColors() != null && !c.getChosenColors().isEmpty()) told.add(String.join(" and ", c.getChosenColors()));
            if (c.getNamedCard() != null && !c.getNamedCard().isEmpty()) told.add(String.join(" and ", c.getNamedCard()));
            if (c.getChosenMode() != null && !c.getChosenMode().isEmpty()) told.add(c.getChosenMode());
            if (told.length() > 0) b.append(",\"chose\":").append(q(told));
        }
        return b.append(more).append('}').toString();
    }

    /** One option in a question. */
    String thing(Object o, String label) {
        if (o instanceof CardView c) return "{\"card\":" + card(c) + (label == null ? "" : ",\"label\":" + q(label)) + "}";
        if (o instanceof PlayerView p) return "{\"player\":" + id(p) + ",\"text\":" + q(p.getName()) + "}";
        if (o instanceof SpellAbilityView s) return "{\"text\":" + q(clean(s.getDescription() == null || s.getDescription().isEmpty() ? s.toString() : s.getDescription(), s.getHostCard())) + cause(s.toString()) + ",\"spell\":" + s.isSpell()
            + (s.getHostCard() == null ? "" : ",\"card\":" + card(s.getHostCard())) + "}";
        if (o instanceof StackItemView s) return "{\"text\":" + q(clean(s.getText(), s.getSourceCard())) + cause(s.getText()) + (s.getSourceCard() == null ? "" : ",\"card\":" + card(s.getSourceCard())) + "}";
        if (o instanceof CardStateView s) return "{\"card\":{\"id\":" + id(s.getCard()) + ",\"title\":" + q(s.getName()) + ",\"f\":" + q(fact(s.getCard(), s)) + ",\"token\":false,\"tapped\":false,\"counters\":0}}";
        if (o instanceof MagicColor.Color c) return "{\"color\":" + q(MagicColor.toShortString(c.getColorMask())) + ",\"text\":" + q(c.getTranslatedName()) + "}";
        if (o instanceof PaperCard p) return "{\"name\":" + q(p.getName()) + ",\"text\":" + q(p.getName()) + "}";
        if (o instanceof CardFaceView f) return "{\"name\":" + q(f.getName()) + ",\"text\":" + q(label == null ? f.toString() : label) + "}";
        return "{\"text\":" + q(label == null ? String.valueOf(o) : label) + "}";
    }

    private static final java.util.regex.Pattern CAUSE = java.util.regex.Pattern.compile("\\[(?:Attacker|Zone Changer|Card|Blocker|Source|Object): ([^\\](]+?)(?: Token)? ?\\((\\d+)\\)");

    /** Which card set a trigger off, so two copies of the same trigger can be told apart. */
    private static String cause(String text) {
        var found = CAUSE.matcher(text == null ? "" : text);
        return found.find() ? ",\"cause\":" + q(found.group(1).trim()) + ",\"cause_id\":" + (Integer.parseInt(found.group(2)) + 1) : "";
    }

    static String clean(String text, CardView host) {
        if (text == null) return "";
        if (host != null) text = text.replace("CARDNAME", host.getCurrentState().getName()).replace("NICKNAME", host.getCurrentState().getName());
        return text.replace("(Targeting ERROR)", "").replace("\\n", "\n").replace("\r", "").trim();
    }

    /** Some spells are listed as abilities without any words. Those are shown as the card itself. */
    static boolean ability(StackItemView s) { return s.isAbility() && s.getText() != null && !s.getText().isBlank(); }

    /** Forge adds what caused a trigger in square brackets at the end. */
    private static String brief(String text) {
        int at = text.indexOf(" [");
        return at > 20 && text.endsWith("]") ? text.substring(0, at) : text;
    }

    static int step(PhaseType p) {
        if (p == null) return 0;
        return switch (p) {
            case UNTAP, UPKEEP -> 0;
            case DRAW -> 1;
            case MAIN1 -> 2;
            case COMBAT_BEGIN, COMBAT_DECLARE_ATTACKERS -> 3;
            case COMBAT_DECLARE_BLOCKERS -> 4;
            case COMBAT_FIRST_STRIKE_DAMAGE, COMBAT_DAMAGE, COMBAT_END -> 5;
            case MAIN2 -> 6;
            default -> 7;
        };
    }

    private String zone(Iterable<CardView> cards) {
        StringJoiner j = new StringJoiner(",", "[", "]");
        if (cards != null) for (CardView c : cards) if (c != null && !(c.isImmutable() && !c.isEmblem())) j.add(card(c));
        return j.toString();
    }

    private static List<CardView> copy(Iterable<CardView> cards) {
        List<CardView> list = new ArrayList<>();
        if (cards != null) for (CardView c : cards) list.add(c);
        return list;
    }

    String board(GameView g, PlayerView me) {
        Map<Integer, StringJoiner> stacks = new HashMap<>();
        Set<Integer> used = new HashSet<>();
        for (PlayerView p : g.getPlayers()) for (CardView c : copy(p.getBattlefield())) used.add(id(c));
        List<StackItemView> stack = new ArrayList<>();
        for (StackItemView s : g.getStack()) {
            // Forge can publish the permanent before removing its resolving
            // spell. Filter before numbering so the next item stays on top.
            // Abilities on that permanent are separate, live stack items.
            CardView source = s.getSourceCard();
            if (!s.isAbility() && !s.isTrigger() && source != null && used.contains(id(source))) continue;
            stack.add(s);
        }
        // Each stack instance has its own X, even when several share a source.
        Map<Integer, Integer> chosenX = new HashMap<>();
        if (!stack.isEmpty()) for (var entry : g.getGame().getStack()) {
            Integer x = entry.getSpellAbility().getXManaCostPaid();
            if (x != null) chosenX.put(entry.getId(), x);
        }
        int top = 0, topOwner = 0;
        for (int i = 0; i < stack.size(); i++) {
            StackItemView s = stack.get(i);
            CardView source = s.getSourceCard();
            // A spell keeps its card's id so the card can be followed from hand to stack to battlefield.
            int uid = !ability(s) && source != null && used.add(id(source)) ? id(source) : id(s);
            StringJoiner aim = new StringJoiner(",", "[", "]");
            for (StackItemView part = s; part != null; part = part.getSubInstance()) {
                if (part.getTargetCards() != null) for (CardView c : part.getTargetCards()) aim.add(q("c:" + id(c)));
                if (part.getTargetPlayers() != null) for (PlayerView p : part.getTargetPlayers()) aim.add(q("p:" + id(p)));
                if (part.getTargetStackItems() != null) for (StackItemView t : part.getTargetStackItems()) aim.add(q("c:" + (ability(t) || t.getSourceCard() == null ? id(t) : id(t.getSourceCard()))));
            }
            String more = ",\"seq\":" + (stack.size() - i) + ",\"aim\":" + aim + ",\"item\":" + s.getId();
            Integer x = chosenX.get(s.getId());
            if (x != null && source != null && !source.isFaceDown() && seat.mayView(source))
                more += ",\"x\":" + x;
            if (ability(s)) {
                more += ",\"ability\":" + q(brief(clean(s.getText(), source))) + ",\"triggered\":" + s.isTrigger();
                if (source != null && seat.mayView(source)) more += ",\"source_id\":" + id(source);
            }
            else if (s.getText() != null) more += ",\"says\":" + q(clean(s.getText(), source));
            int owner = id(s.getActivatingPlayer());
            if (source != null) stacks.computeIfAbsent(owner, k -> new StringJoiner(",", "[", "]")).add(card(source, uid, more));
            if (i == 0) {
                top = uid;
                topOwner = owner;
            }
        }
        // A spell whose targets and costs are still being chosen is on the stack but not yet a stack item.
        StringJoiner casting = new StringJoiner(",", "[", "]");
        for (Card c : g.getGame().getStackZone().getCards()) {
            CardView v = c.getView();
            if (used.add(id(v))) casting.add(card(v, id(v), ",\"seq\":500,\"casting\":true,\"aim\":[],\"owner\":" + id(v.getController())));
        }
        int waiting = 0;
        for (PlayerView p : g.getPlayers()) if (p.getHasPriority()) waiting = id(p);
        StringJoiner players = new StringJoiner(",", "{", "}");
        List<CardView> leaders = new ArrayList<>();
        for (PlayerView p : g.getPlayers()) if (p.getCommanders() != null) leaders.addAll(p.getCommanders());
        for (PlayerView p : g.getPlayers()) {
            StringJoiner mana = new StringJoiner(",", "{", "}");
            for (String c : new String[]{"C", "W", "U", "B", "R", "G"}) mana.add(q(c) + ":" + p.getMana(c.equals("C") ? (byte) forge.card.mana.ManaAtom.COLORLESS : MagicColor.fromName(c)));
            StringJoiner wounds = new StringJoiner(",", "{", "}");
            for (CardView c : leaders) if (p.getCommanderDamage(c) > 0) wounds.add(q(id(c)) + ":" + p.getCommanderDamage(c));
            StringJoiner lead = new StringJoiner(",", "[", "]");
            if (p.getCommanders() != null) for (CardView c : p.getCommanders()) lead.add(card(c));
            StringJoiner marks = new StringJoiner(",", "[", "]");
            if (p.getCounters() != null) for (CounterType t : p.getCounters().elementSet()) marks.add("[" + q(t.getName().toLowerCase()) + "," + p.getCounters().count(t) + "]");
            List<CardView> library = copy(p.getLibrary());
            boolean mine = p.equals(me);
            StringJoiner z = new StringJoiner(",", "{", "}");
            z.add("\"Field\":" + zone(copy(p.getBattlefield()))).add("\"Command\":" + zone(copy(p.getCommand())));
            z.add("\"Graveyard\":" + zone(copy(p.getGraveyard()))).add("\"Exile\":" + zone(copy(p.getExile())));
            z.add("\"Stack\":" + stacks.getOrDefault(id(p), new StringJoiner("", "[", "]")));
            if (mine) z.add("\"Hand\":" + zone(copy(p.getHand())));
            players.add(q(id(p)) + ":{\"name\":" + q(p.getName()) + ",\"life\":" + p.getLife() + ",\"hand\":" + p.getZoneSize(ZoneType.Hand) + ",\"left\":" + p.getZoneSize(ZoneType.Library)
                + ",\"lost\":" + p.getHasLost() + ",\"mana\":" + mana + ",\"wounds\":" + wounds + ",\"leaders\":" + lead + ",\"marks\":" + marks + ",\"mulligans\":" + Table.story.mulligans(p) + ",\"ai\":" + p.isAI()
                + (!library.isEmpty() && library.get(0) != null && !p.getHasLost() && seat.mayView(library.get(0)) ? ",\"top\":" + card(library.get(0)) : "")
                + (mine ? ",\"extra\":" + zone(copy(p.getFlashback())) : "") + ",\"zones\":" + z + "}");
        }
        StringJoiner fights = new StringJoiner(",", "{", "}");
        CombatView combat = g.getCombat();
        if (combat != null && combat.getNumAttackers() > 0) for (CardView a : combat.getAttackers()) {
            GameEntityView d = combat.getDefender(a);
            Set<Integer> guards = new LinkedHashSet<>();
            var blockers = combat.getBlockers(a);
            if (blockers != null) for (CardView b : blockers) guards.add(id(b));
            var planned = combat.getPlannedBlockers(a);
            if (planned != null) for (CardView b : planned) guards.add(id(b));
            StringJoiner list = new StringJoiner(",", "[", "]");
            for (int b : guards) list.add(Integer.toString(b));
            PlayerView victim = d instanceof PlayerView p ? p : d instanceof CardView c ? c.getController() : null;
            fights.add(q(id(a)) + ":{\"target\":" + id(victim) + ",\"object\":" + (d instanceof CardView ? id(d) : 0) + ",\"blockers\":" + list + ",\"blocked\":" + !guards.isEmpty() + "}");
        }
        int winner = 0;
        if (Table.over || g.isGameOver()) for (PlayerView p : g.getPlayers()) if (!p.getHasLost()) winner = id(p);
        // Who everyone is waiting for, which can be several people at once.
        StringJoiner deciding = new StringJoiner(",", "[", "]");
        for (Seat s : Table.seats) if (s.asking()) deciding.add(Integer.toString(s.who()));
        return "\"turn\":" + g.getTurn() + ",\"step\":" + step(g.getPhase()) + ",\"active\":" + id(g.getPlayerTurn()) + ",\"me\":" + id(me) + ",\"top\":" + top + ",\"top_owner\":" + topOwner
            + ",\"over\":" + (Table.over || g.isGameOver()) + ",\"winner\":" + winner + ",\"day\":" + q(seat.getDayTime()) + ",\"priority\":" + waiting + ",\"casting\":" + casting + ",\"attacks\":" + fights + ",\"players\":" + players + ",\"deciding\":" + deciding + ",\"log\":" + Table.story.json(60) + (Table.over || g.isGameOver() ? ",\"summary\":" + Table.story.summary() : "") + Table.rewind.json() + Table.combos.json(id(me), known);
    }
}
