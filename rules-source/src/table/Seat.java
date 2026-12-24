package table;

import forge.LobbyPlayer;
import forge.ai.ComputerUtilMana;
import forge.ai.PlayerControllerAi;
import forge.deck.CardPool;
import forge.game.GameEntityView;
import forge.game.GameView;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardView;
import forge.game.phase.PhaseType;
import forge.game.player.DelayedReveal;
import forge.game.player.IHasIcon;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityView;
import forge.game.spellability.StackItemView;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.AbstractGuiGame;
import forge.gamemodes.match.Selection;
import forge.gamemodes.match.input.*;
import forge.item.PaperCard;
import forge.localinstance.skin.FSkinProp;
import forge.player.PlayerControllerHuman;
import forge.player.PlayerZoneUpdate;
import forge.trackable.TrackableCollection;
import forge.trackable.TrackableObject;
import forge.util.FSerializableFunction;
import forge.util.ITriggerEvent;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

/** One person at the table. Forge asks its questions here and the game window answers them. */
final class Seat extends AbstractGuiGame {
    final int number;
    private PlayerView me;
    private final Set<String> known = new HashSet<>();
    private final ExecutorService clicks = Executors.newSingleThreadExecutor(quiet("Clicks"));
    private final ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor(quiet("Updates"));
    private ScheduledFuture<?> due;
    // The prompt on screen.
    private String text = "", okLabel = "", cancelLabel = "";
    private boolean okOn, cancelOn;
    private CardView subject;
    private volatile Input current;
    private volatile int turnstile;
    private Object pressed;
    private int priced;
    private final Map<Integer, String> prices = new ConcurrentHashMap<>();
    // How this person likes to play.
    private volatile boolean autoPay = true, full;
    private final Set<Integer> mine = ConcurrentHashMap.newKeySet(), theirs = ConcurrentHashMap.newKeySet();
    private volatile boolean gone, out;
    private final BlockingQueue<String[]> replies = new LinkedBlockingQueue<>();
    private int questions;
    /** Sends the question being waited on once more, for someone who has just come back. */
    private volatile Runnable open;

    Seat(int number) { this.number = number; }

    private static ThreadFactory quiet(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    private PlayerControllerHuman hand() { return (PlayerControllerHuman) getGameController(); }

    // ------------------------------------------------------------ Telling the window what is going on

    /** Prompt, buttons and board change separately. Wait for them to settle, then send one picture. */
    private void later() {
        synchronized (clock) {
            if (due != null) due.cancel(false);
            due = clock.schedule(this::now, 25, TimeUnit.MILLISECONDS);
        }
    }

    void now() {
        for (int attempt = 0; attempt < 6; attempt++) {
            try {
                show();
                return;
            } catch (RuntimeException changing) {
                // The game moved while it was being read. Read it again.
                if (attempt == 5) changing.printStackTrace();
                try {
                    Thread.sleep(8);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    private synchronized void show() {
        GameView g = getGameView();
        if (g == null || me == null) return;
        PlayerControllerHuman c = hand();
        Input asked = c == null || Table.over ? null : c.getInputQueue().getInput();
        if (out && asked != null) {
            // The game may still be waiting for someone who has given up. Let it move on without them.
            clicks.execute(() -> {
                if (stopped()) c.getInputQueue().clearInputs();
            });
        }
        if (gone) return;
        final Input input = out ? null : asked;
        if (input != current) {
            current = input;
            turnstile++;
            pressed = null;
        }
        if (input != null && press(c, input, g)) return;
        Set<String> before = new HashSet<>(known);
        try {
            Look look = new Look(this, known);
            Selection s = getSelection();
            StringBuilder b = new StringBuilder(look.board(g, me));
            b.append(",\"n\":").append(turnstile).append(",\"input\":").append(Look.q(input == null ? "" : name(input)));
            if (input != null) {
                if (input instanceof InputPassPriority && priced != turnstile) {
                    // Working out costs touches the game, so it waits its turn with the clicks, while the game waits for this seat.
                    priced = turnstile;
                    clicks.execute(() -> {
                        if (!waiting(c, input)) return;
                        price(c);
                        later();
                    });
                }
                b.append(",\"text\":").append(Look.q(Look.clean(text, subject))).append(",\"ok\":").append(Look.q(okOn ? okLabel : "")).append(",\"cancel\":").append(Look.q(cancelOn ? cancelLabel : ""));
                b.append(",\"undo\":").append(c.canUndoLastAction());
                CardView about = subject == null && input instanceof InputConfirm ? asker(input) : subject;
                if (about != null) b.append(",\"subject\":").append(look.card(about));
                b.append(",\"min\":").append(s.min()).append(",\"max\":").append(s.max());
                StringJoiner offered = new StringJoiner(",", "[", "]"), chosen = new StringJoiner(",", "[", "]"), playable = new StringJoiner(",", "[", "]"), paying = new StringJoiner(",", "[", "]");
                for (CardView v : s.cards()) offered.add(mark(v));
                for (TrackableObject t : s.targets()) offered.add(mark(t));
                for (TrackableObject t : s.chosen()) chosen.add(mark(t));
                Set<Integer> once = new HashSet<>();
                for (CardView v : s.actionable()) {
                    if (once.add(Look.id(v))) playable.add(Integer.toString(Look.id(v)));
                    else paying.add(Integer.toString(Look.id(v)));
                }
                b.append(",\"select\":").append(offered).append(",\"chosen\":").append(chosen).append(",\"playable\":").append(playable).append(",\"paying\":").append(paying);
            }
            StringJoiner tags = new StringJoiner(",", "{", "}");
            for (var e : prices.entrySet()) tags.add(Look.q(e.getKey()) + ":" + Look.q(e.getValue()));
            b.append(",\"prices\":").append(tags).append(',').append(look.facts());
            Table.send(number, "state", b.toString());
        } catch (RuntimeException e) {
            known.retainAll(before);
            throw e;
        }
    }

    /** A yes or no question about an ability doesn't pass its card along, so look inside. */
    private static CardView asker(Input input) {
        try {
            var field = InputConfirm.class.getDeclaredField("sa");
            field.setAccessible(true);
            return field.get(input) instanceof SpellAbility sa ? CardView.get(sa.getHostCard()) : null;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static String mark(TrackableObject o) {
        if (o instanceof PlayerView p) return "\"p:" + Look.id(p) + "\"";
        if (o instanceof StackItemView s) return "\"c:" + (Look.ability(s) || s.getSourceCard() == null ? Look.id(s) : Look.id(s.getSourceCard())) + "\"";
        return "\"c:" + Look.id((GameEntityView) o) + "\"";
    }

    private static String name(Input input) {
        for (Class<?> c = input.getClass(); c != null; c = c.getSuperclass()) if (c.getSimpleName().startsWith("Input")) return c.getSimpleName().substring(5);
        return "Other";
    }

    // ------------------------------------------------------------ Passing for you when there is nothing to decide

    /** Presses the obvious button. Returns true when it did, since the picture is about to change. */
    private boolean press(PlayerControllerHuman c, Input input, GameView g) {
        Object key = null;
        if (input instanceof InputPassPriority && !full) {
            StackItemView top = g.peekStack();
            // Your own spells resolve by themselves. Other people's wait only if you could answer.
            if (top != null && (me.equals(top.getActivatingPlayer()) || !me.hasAvailableActions())) key = input;
        } else if (input instanceof InputPayMana && autoPay && okOn) key = text + okLabel;
        else if (input instanceof InputConfirm && text.contains("won the coin toss")) key = input;
        else if (input instanceof InputSelectEntitiesFromList && text.contains("won the coin toss")) {
            if (input == pressed) return true;
            pressed = input;
            clicks.execute(() -> c.selectPlayer(me, null));
            return true;
        }
        if (key == null) return false;
        if (key.equals(pressed)) return !(input instanceof InputPayMana);
        pressed = key;
        clicks.execute(() -> {
            if (waiting(c, input)) c.selectButtonOk();
        });
        return true;
    }

    /** Where Arena would stop: your main phases, after blocks, when you are attacked, and just before your turn. */
    @Override
    public boolean isUiSetToSkipPhase(PlayerView turn, PhaseType phase) {
        if (gone) return true;
        if (full) return false;
        boolean acts = me.hasAvailableActions();
        int step = Look.step(phase);
        if (turn.equals(me)) {
            if (phase == PhaseType.MAIN1 || phase == PhaseType.MAIN2) return false;
            if (mine.contains(step) && phase != PhaseType.COMBAT_BEGIN && phase != PhaseType.COMBAT_END && phase != PhaseType.CLEANUP) return false;
            return !(phase == PhaseType.COMBAT_DECLARE_BLOCKERS && acts && getGameView().getCombat() != null);
        }
        if (theirs.contains(step) && phase != PhaseType.COMBAT_BEGIN && phase != PhaseType.COMBAT_END && phase != PhaseType.CLEANUP) return false;
        if (!acts) return true;
        if (phase == PhaseType.COMBAT_DECLARE_ATTACKERS) {
            var combat = getGameView().getCombat();
            if (combat != null) for (CardView a : combat.getAttackers()) if (me.equals(combat.getDefender(a))) return false;
        }
        if (phase == PhaseType.END_OF_TURN) {
            Player now = hand().getGame().getPlayer(turn);
            return hand().getGame().getNextPlayerAfter(now) != hand().getPlayer();
        }
        return true;
    }

    // ------------------------------------------------------------ Costs

    private void asComputer(Player p, Runnable work) { p.runWithController(work, new PlayerControllerAi(p.getGame(), p, p.getOriginalLobbyPlayer())); }

    private static SpellAbility cast(Card card, Player p) {
        SpellAbility sa = card.getFirstSpellAbility();
        if (sa == null || card.isLand()) return null;
        sa.setActivatingPlayer(p);
        return sa;
    }

    /** What each card would cost right now, with commander tax, discounts and extra charges. */
    private void price(PlayerControllerHuman c) {
        Player p = c.getPlayer();
        Map<Integer, String> found = new HashMap<>();
        asComputer(p, () -> {
            for (ZoneType z : new ZoneType[]{ZoneType.Hand, ZoneType.Command, ZoneType.Flashback}) for (Card card : p.getCardsIn(z)) {
                try {
                    SpellAbility sa = cast(card, p);
                    if (sa == null || sa.getPayCosts() == null || !sa.getPayCosts().hasManaCost()) continue;
                    String cost = ComputerUtilMana.calculateManaCost(sa.getPayCosts(), sa, p, true, 0, false).toString();
                    if (card.getManaCost().toString().contains("{X}") && !cost.contains("{X}")) cost = "{X}" + cost;
                    found.put(card.getId() + 1, cost.isEmpty() ? "{0}" : cost);
                } catch (RuntimeException odd) {
                    // The printed cost is shown instead.
                }
            }
        });
        prices.keySet().retainAll(found.keySet());
        prices.putAll(found);
    }

    /** True while the game is stopped at this prompt. A finished prompt can stay listed for a moment after it is answered. */
    private static boolean waiting(PlayerControllerHuman c, Input input) {
        if (input == null || c.getInputQueue().getInput() != input) return false;
        try {
            var done = InputBase.class.getDeclaredField("finished");
            done.setAccessible(true);
            return !done.getBoolean(input);
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    private void plan(int id) {
        PlayerControllerHuman c = hand();
        if (!waiting(c, c.getInputQueue().getInput())) return;
        Card card = card(id);
        if (card == null) return;
        Player p = c.getPlayer();
        StringJoiner found = new StringJoiner(",", "[", "]");
        asComputer(p, () -> {
            SpellAbility sa = cast(card, p);
            if (sa == null) return;
            CardCollection sources = ComputerUtilMana.getManaSourcesToPayCost(ComputerUtilMana.calculateManaCost(sa.getPayCosts(), sa, p, true, 0, false), sa, p, false);
            if (sources != null) for (Card s : sources) found.add(Integer.toString(s.getId() + 1));
        });
        Table.send(number, "fx", "\"type\":\"plan\",\"card\":" + id + ",\"sources\":" + found);
    }

    // ------------------------------------------------------------ Clicks from the window

    private Card card(int id) {
        for (Card c : hand().getGame().getCardsInGame()) if (c.getId() + 1 == id) return c;
        return null;
    }

    private CardView view(String id) {
        Card c = card(Integer.parseInt(id));
        return c == null ? null : c.getView();
    }

    private PlayerView player(String id) {
        for (PlayerView p : getGameView().getPlayers()) if (Look.id(p) == Integer.parseInt(id)) return p;
        return null;
    }

    private static final ITriggerEvent RIGHT = new ITriggerEvent() {
        public int getButton() { return 3; }
        public int getX() { return 0; }
        public int getY() { return 0; }
    };

    /** The game is stopped at this seat's prompt, so it is safe to change things. */
    boolean stopped() { return getGameView() != null && hand() != null && waiting(hand(), hand().getInputQueue().getInput()); }

    void giveUp() {
        if (out) return;
        out = true;
        hand().concede();
        later();
    }

    /** Waits behind the clicks, so nothing else is touching the game. */
    void inTurn(Runnable work) { clicks.execute(work); }

    void receive(String[] w) {
        if (w[1].equals("reply")) {
            replies.add(new String[]{w[2], w[3]});
            return;
        }
        if (w[1].equals("fresh")) {
            // A window that has lost its connection knows nothing any more. Tell it everything again.
            synchronized (this) {
                known.clear();
            }
            now();
            Runnable again = open;
            if (again != null) again.run();
            later();
            return;
        }
        if (w[1].equals("concede")) {
            if (w.length > 2) gone = true;
            Table.leaving.add(this);
            replies.add(new String[]{"leave", ""});
            return;
        }
        clicks.execute(() -> {
            try {
                click(w);
            } catch (Throwable t) {
                t.printStackTrace();
                refuse("");
            }
        });
    }

    private void refuse(String why) { Table.send(number, "refused", "\"text\":" + Look.q(why)); }

    private void click(String[] w) {
        PlayerControllerHuman c = hand();
        switch (w[1]) {
            // The number says which prompt was on screen, so a late double click can't answer the next one.
            case "ok" -> {
                if (stale(w)) return;
                c.selectButtonOk();
            }
            case "cancel" -> {
                if (stale(w)) return;
                c.selectButtonCancel();
            }
            case "end" -> {
                if (stale(w)) return;
                c.getYieldController().setAutoPassUntilEndOfTurn(true);
                if (c.getInputQueue().getInput() instanceof InputPassPriority) c.selectButtonOk();
            }
            case "undo" -> {
                if (!c.tryUndoLastAction()) refuse("There is nothing to take back.");
            }
            case "card" -> {
                if (w.length > 3 && Integer.parseInt(w[3]) != turnstile || !waiting(c, c.getInputQueue().getInput())) return;
                CardView v = view(w[2]);
                String before = text;
                if (v == null || !c.selectCard(v, null, null)) {
                    // Taking back a target also counts as "not selected". Only speak up when something was wrong.
                    int why = text.indexOf(" - Cannot");
                    if (why >= 0) refuse(text.substring(why + 3));
                    else if (text.equals(before)) refuse("");
                }
            }
            case "player" -> c.selectPlayer(player(w[2]), null);
            case "item" -> {
                for (StackItemView s : getGameView().getStack()) if (Look.id(s) == Integer.parseInt(w[2]) || s.getSourceCard() != null && Look.id(s.getSourceCard()) == Integer.parseInt(w[2])) {
                    c.selectStackItem(s);
                    return;
                }
            }
            // attack <p:player or c:card> <attackers>
            case "attack" -> {
                if (!(c.getInputQueue().getInput() instanceof InputAttack)) return;
                if (w[2].startsWith("p:")) c.selectPlayer(player(w[2].substring(2)), null);
                else c.selectCard(view(w[2].substring(2)), null, null);
                boolean any = false;
                for (String id : w[3].split(",")) {
                    CardView v = view(id);
                    var combat = getGameView().getCombat();
                    if (v == null) continue;
                    if (combat != null && combat.isAttacking(v) && w[2].endsWith(":" + Look.id(combat.getDefender(v)))) continue;
                    any |= c.selectCard(v, null, null);
                }
                if (!any) refuse("That creature can't attack there.");
            }
            case "retreat", "unblock" -> {
                for (String id : w[2].split(",")) c.selectCard(view(id), null, RIGHT);
            }
            // block <blocker> <attacker>
            case "block" -> {
                if (!(c.getInputQueue().getInput() instanceof InputBlock)) return;
                CardView guard = view(w[2]);
                c.selectCard(guard, null, RIGHT);
                c.selectCard(view(w[3]), null, null);
                if (!c.selectCard(guard, null, null)) refuse("That creature can't block it.");
            }
            case "mana" -> c.useMana(w[2].equals("C") ? (byte) forge.card.mana.ManaAtom.COLORLESS : forge.card.MagicColor.fromName(w[2]));
            case "plan" -> plan(Integer.parseInt(w[2]));
            case "auto" -> autoPay = w[2].equals("1");
            case "full" -> full = w[2].equals("1");
            case "stops" -> {
                read(mine, w[2]);
                read(theirs, w[3]);
            }
            case "state" -> { }
            default -> System.err.println("Unknown click " + w[1]);
        }
        later();
    }

    private boolean stale(String[] w) { return w.length > 2 && Integer.parseInt(w[2]) != turnstile; }

    private static void read(Set<Integer> into, String list) {
        into.clear();
        for (String s : list.split(",")) if (!s.isBlank()) into.add(Integer.parseInt(s));
    }

    // ------------------------------------------------------------ Questions

    /** Sends a question and waits. Someone who has left gives the smallest legal answer. */
    private String question(String type, String title, CardView about, String fallback, Function<Look, String> body) {
        final int n;
        if (gone) return fallback;
        synchronized (this) {
            n = ++questions;
        }
        Runnable send = () -> {
            synchronized (this) {
                Look look = new Look(this, known);
                String rest = body.apply(look);
                String card = about == null ? "" : ",\"subject\":" + look.card(about);
                Table.send(number, "ask", "\"n\":" + n + ",\"type\":\"" + type + "\",\"title\":" + Look.q(Look.clean(title, about)) + card + "," + rest + "," + look.facts());
            }
        };
        open = send;
        send.run();
        try {
            while (!gone) {
                String[] r = replies.take();
                if (r[0].equals(Integer.toString(n))) return r[1];
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            if (open == send) open = null;
        }
        return fallback;
    }

    private static String first(int n) {
        StringJoiner j = new StringJoiner(",");
        for (int i = 0; i < n; i++) j.add(Integer.toString(i));
        return j.toString();
    }

    private <T> List<T> ask(String type, String title, CardView about, List<T> from, int min, int max, Function<T, String> label) {
        if (from == null || from.isEmpty()) return new ArrayList<>();
        final int most = max < 0 || max > from.size() ? from.size() : max, least = Math.max(0, Math.min(min, from.size()));
        String answer = question(type, title, about, first(least), look -> {
            StringJoiner j = new StringJoiner(",", "[", "]");
            for (T o : from) j.add(look.thing(o, label == null ? null : label.apply(o)));
            return "\"min\":" + least + ",\"max\":" + most + ",\"options\":" + j;
        });
        List<T> picked = new ArrayList<>();
        for (String i : answer.split(",")) if (!i.isBlank() && Integer.parseInt(i.trim()) < from.size()) picked.add(from.get(Integer.parseInt(i.trim())));
        if (picked.size() < least || picked.size() > most) return new ArrayList<>(from.subList(0, least));
        return picked;
    }

    private boolean yes(String title, CardView about, String yes, String no) {
        return ask("confirm", title, about, List.of(yes, no), 1, 1, null).get(0).equals(yes);
    }

    @Override
    public SpellAbilityView getAbilityToPlay(CardView host, List<SpellAbilityView> list, ITriggerEvent e) {
        if (list.isEmpty()) return null;
        if (list.size() == 1 && !list.get(0).promptIfOnlyPossibleAbility()) return list.get(0);
        List<SpellAbilityView> r = ask("ability", "Choose an Ability", host, list, 0, 1, null);
        return r.isEmpty() ? null : r.get(0);
    }

    /** Shares out numbers. Each row has a least amount, and all of them must add up to the total. */
    private int[] share(String title, CardView about, int total, List<Object> rows, int[] lethal, int least, int[] start) {
        StringJoiner given = new StringJoiner(",");
        for (int n : start) given.add(Integer.toString(n));
        String answer = question("share", title, about, given.toString(), look -> {
            StringJoiner j = new StringJoiner(",", "[", "]"), k = new StringJoiner(",", "[", "]");
            for (Object o : rows) j.add(look.thing(o, null));
            for (int n : lethal) k.add(Integer.toString(n));
            return "\"total\":" + total + ",\"least\":" + least + ",\"start\":[" + given + "],\"lethal\":" + k + ",\"options\":" + j;
        });
        int[] out = new int[rows.size()];
        int sum = 0, i = 0;
        for (String s : answer.split(",")) if (i < out.length && !s.isBlank()) sum += out[i++] = Integer.parseInt(s.trim());
        return sum == total ? out : start;
    }

    @Override
    public Map<CardView, Integer> assignCombatDamage(CardView attacker, List<CardView> blockers, int damage, GameEntityView defender, boolean overrideOrder, boolean maySkip) {
        Map<CardView, Integer> result = new LinkedHashMap<>();
        if (damage <= 0) return result;
        boolean touch = attacker.getCurrentState().hasDeathtouch(), through = defender != null && (attacker.getCurrentState().hasTrample() || overrideOrder);
        List<Object> rows = new ArrayList<>(blockers);
        if (through) rows.add(defender);
        int[] lethal = new int[rows.size()], start = new int[rows.size()];
        int left = damage;
        for (int i = 0; i < blockers.size(); i++) {
            lethal[i] = touch ? Math.min(1, blockers.get(i).getLethalDamage()) : Math.max(0, blockers.get(i).getLethalDamage());
            start[i] = Math.min(left, lethal[i]);
            left -= start[i];
        }
        start[rows.size() - 1] += left;
        // Nothing to decide when one blocker takes it all.
        int[] out = rows.size() == 1 || !touch && lethal[0] >= damage && !overrideOrder ? start : share("Assign Combat Damage", attacker, damage, rows, lethal, 0, start);
        for (int i = 0; i < blockers.size(); i++) result.put(blockers.get(i), out[i]);
        if (through) result.put(null, out[rows.size() - 1]);
        return result;
    }

    @Override
    public Map<Object, Integer> assignGenericAmount(CardView source, Map<Object, Integer> target, int amount, boolean atLeastOne, String label) {
        List<Object> rows = new ArrayList<>(target.keySet());
        int[] start = new int[rows.size()];
        int left = amount;
        if (atLeastOne) for (int i = 0; i < start.length && left > 0; i++, left--) start[i] = 1;
        for (int i = 0; i < start.length && left > 0; i++) {
            int more = Math.min(left, Math.max(0, target.get(rows.get(i)) - start[i]));
            start[i] += more;
            left -= more;
        }
        int[] out = share("Divide " + amount + " " + label, source, amount, rows, new int[rows.size()], atLeastOne ? 1 : 0, start);
        Map<Object, Integer> result = new LinkedHashMap<>();
        for (int i = 0; i < out.length; i++) result.put(rows.get(i), out[i]);
        return result;
    }

    private Integer amount(String title, int min, int max) {
        if (max <= min) return min;
        int most = max > min + 999 ? min + 999 : max;
        int start = min;
        if (title.contains("X")) {
            // Begin at what the mana on the table could pay for.
            try {
                int spare = ComputerUtilMana.getAvailableManaEstimate(hand().getPlayer());
                Card c = null;
                for (Card onStack : hand().getGame().getStackZone().getCards()) c = onStack;
                start = Math.max(min, Math.min(most, spare - (c == null ? 0 : c.getManaCost().getCMC())));
            } catch (RuntimeException unknown) {
                start = min;
            }
        }
        final int first = start;
        String r = question("number", title, subject, Integer.toString(min), look -> "\"min\":" + min + ",\"max\":" + most + ",\"start\":" + first);
        return r.isBlank() ? null : Integer.valueOf(Math.max(min, Math.min(most, Integer.parseInt(r))));
    }

    @Override public Integer getInteger(String title, int min, int max, boolean down) { return amount(title, min, max); }
    @Override public Integer getInteger(String title, int min, int max, int cutoff) { return amount(title, min, max); }

    @Override
    public <T> List<T> getChoices(String title, int min, int max, List<T> from, List<T> already, FSerializableFunction<T, String> label) {
        if (max < 0 && min < 0) {
            // Forge warns about cards its computer players use badly. Nobody at the table needs that.
            if (title.startsWith("AI can't play")) return new ArrayList<>();
            ask("reveal", title, null, from, 0, 0, label == null ? null : label::apply);
            return new ArrayList<>();
        }
        return ask("choose", title, subjectFor(from), from, min, max, label == null ? null : label::apply);
    }

    private CardView subjectFor(List<?> from) { return !from.isEmpty() && from.get(0) instanceof SpellAbilityView s ? s.getHostCard() : null; }

    @Override
    public <T> List<T> many(String title, String caption, int min, int max, List<T> from, List<T> already, CardView about) {
        List<T> all = new ArrayList<>(from);
        if (already != null) all.addAll(already);
        return ask("choose", title, about, all, min, max, null);
    }

    @Override
    public <T> OrderResult<T> order(String title, String top, int leastLeft, int mostLeft, List<T> from, List<T> already, CardView about, boolean side, boolean remember) {
        List<T> all = new ArrayList<>(already == null ? List.of() : already);
        if (from != null) all.addAll(from);
        if (leastLeft == 0 && mostLeft == 0) {
            if (all.size() < 2) return new OrderResult<>(all, false);
            List<T> r = ask("order", title + "\n" + top, about, all, all.size(), all.size(), null);
            return new OrderResult<>(r, remember);
        }
        int size = all.size();
        return new OrderResult<>(ask("choose", title, about, all, mostLeft < 0 ? 0 : size - mostLeft, leastLeft < 0 ? size : size - leastLeft, null), false);
    }

    @Override
    public List<CardView> manipulateCardList(String title, Iterable<CardView> cards, Iterable<CardView> movable, boolean toTop, boolean toBottom, boolean anywhere) {
        List<CardView> all = new ArrayList<>(), move = new ArrayList<>();
        for (CardView c : cards) all.add(c);
        for (CardView c : movable) move.add(c);
        List<CardView> low = toBottom && !move.isEmpty() ? ask("choose", title + "\nChoose cards for the bottom.", null, move, toTop ? 0 : move.size(), move.size(), null) : new ArrayList<>();
        List<CardView> high = new ArrayList<>(move);
        high.removeAll(low);
        if (high.size() > 1) high = ask("order", title + "\nTop first.", null, high, high.size(), high.size(), null);
        all.removeAll(move);
        List<CardView> result = new ArrayList<>(high);
        result.addAll(all);
        result.addAll(low);
        return result;
    }

    @Override
    public GameEntityView chooseSingleEntityForEffect(String title, List<? extends GameEntityView> from, DelayedReveal shown, boolean optional) {
        List<GameEntityView> r = ask("choose", title, null, new ArrayList<GameEntityView>(from), optional ? 0 : 1, 1, null);
        return r.isEmpty() ? null : r.get(0);
    }

    @Override
    public List<GameEntityView> chooseEntitiesForEffect(String title, List<? extends GameEntityView> from, int min, int max, DelayedReveal shown) {
        return ask("choose", title, null, new ArrayList<GameEntityView>(from), min, max, null);
    }

    @Override public boolean showConfirmDialog(String m, String title, String yes, String no, boolean d) { return yes(m, null, yes, no); }
    @Override public boolean confirm(CardView c, String m, boolean d, List<String> o) { return o == null || o.size() != 2 ? yes(m, c, "Yes", "No") : yes(m, c, o.get(0), o.get(1)); }
    @Override public int showOptionDialog(String m, String title, FSkinProp icon, List<String> o, int d) { return o.indexOf(ask("choose", m, null, o, 1, 1, null).get(0)); }

    @Override
    public String showInputDialog(String m, String title, FSkinProp icon, String start, List<String> o, boolean numeric) {
        if (o != null && !o.isEmpty()) return ask("choose", m, null, o, 1, 1, null).get(0);
        return question("words", m, null, start == null ? "" : start, look -> "\"start\":" + Look.q(start));
    }

    @Override public void message(String m, String title) { if (!gone) Table.send(number, "notice", "\"text\":" + Look.q(m)); }
    @Override public void showErrorDialog(String m, String title) { message(m, title); }
    @Override public void flashIncorrectAction() { refuse(""); }

    // ------------------------------------------------------------ Everything that changes the picture

    @Override public void openView(TrackableCollection<PlayerView> mine) { me = mine.iterator().next(); setCurrentPlayer(me); }
    @Override public void showPromptMessage(PlayerView p, String m, CardView c) { text = m == null ? "" : m; subject = c; later(); }
    @Override public void updateButtons(PlayerView p, String a, String b, boolean x, boolean y, boolean focus) { okLabel = a; cancelLabel = b; okOn = x; cancelOn = y; later(); }
    @Override public void setSelection(Selection s) { super.setSelection(s); later(); }
    @Override public void updateZones(Iterable<PlayerZoneUpdate> z) { later(); }
    @Override public void updateCards(Iterable<CardView> c) { later(); }
    @Override public void updateStack() { later(); }
    @Override public void updateLives(Iterable<PlayerView> p) { later(); }
    @Override public void updateManaPool(Iterable<PlayerView> p) { later(); }
    @Override public void updatePhase(boolean save) { later(); }
    @Override public void updateTurn(PlayerView p) { later(); }
    @Override public void showCombat() { later(); }
    @Override public void finishGame() { later(); }
    @Override public void setCard(CardView c) { }
    @Override public void setPanelSelection(CardView c) { }
    @Override protected void updateCurrentPlayer(PlayerView p) { }
    @Override public void alertUser() { }
    @Override public void setPlayerAvatar(LobbyPlayer p, IHasIcon i) { }
    @Override public boolean canPickStackTargets() { return true; }
    @Override public List<PaperCard> sideboard(CardPool side, CardPool main, String message) { return null; }
}
