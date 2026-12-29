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
import forge.gui.control.FControlGameEventHandler;
import forge.gamemodes.match.AbstractGuiGame;
import forge.gamemodes.match.Selection;
import forge.gamemodes.match.input.*;
import forge.item.PaperCard;
import forge.localinstance.skin.FSkinProp;
import forge.player.GamePlayerUtil;
import forge.player.LobbyPlayerHuman;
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
    // Publish the number and the exact Forge input together. A queued click belongs to both.
    record Prompt(int number, Input input) { }
    private volatile Prompt current = new Prompt(0, null);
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
    /** Has asked to concede, so nothing more is asked of this person. */
    private volatile boolean conceding;
    /** Backed out of a spell halfway. The next payment or target prompt is cancelled for them. */
    private volatile boolean abandoned, backedOut;
    /** A prompt that needs this person is up. */
    private volatile boolean busy;
    // Spells with several modes ask for them one at a time. A new chance to act starts a new count.
    private int modeCard, modePrompt, modeCount, chances;
    private String modesPicked = "";
    /** The card this person has just said yes to, so its cost isn't asked about again. */
    private volatile int agreed;
    /** The card that was refused for want of mana. Playing it again goes ahead. */
    private int shortOf;

    /** The name everyone sees. Someone who takes over a computer's seat brings their own. */
    private volatile String name;
    /** The connection dropped, so this person can't answer right now. */
    private volatile boolean away;
    /** Who makes the decisions: the person, or the computer that stands in for them. */
    private boolean person;
    private PlayerControllerAi brain;

    Seat(int number, String name, boolean computer) {
        this.number = number;
        this.name = name;
        gone = computer;
        person = !computer;
    }

    private static ThreadFactory quiet(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    private PlayerControllerHuman hand() { return (PlayerControllerHuman) getGameController(); }

    // ------------------------------------------------------------ People and computers taking over from each other

    /** Nobody is sitting here, so a computer plays or the seat is out. */
    boolean empty() { return gone; }
    String name() { return name; }
    /** Has a say in what the whole table does. */
    boolean needsVote() { return !gone && !out && me != null && !me.getHasLost(); }
    boolean votes() { return !away && needsVote(); }
    void say(String text) { if (!gone) Table.send(number, "notice", "\"text\":" + Look.q(text)); }

    private Player body() { return Table.match.getGame().getRegisteredPlayers().get(number - 1); }

    /** Hands the seat to a computer. Runs only while the game stands still. */
    private void toComputer() {
        Player p = body();
        gone = true;
        if (out || p.hasLost() || p.getGame().isGameOver() || !person) return;
        PlayerControllerHuman c = hand();
        for (Player other : p.getGame().getPlayers()) if (other != p) other.removeController(p);
        Input asked = c.getInputQueue().getInput();
        brain = new PlayerControllerAi(p.getGame(), p, GamePlayerUtil.createAiPlayer(name, 0));
        person = false;
        p.dangerouslySetController(brain);
        busy = false;
        Table.company();
        Table.story.note("A computer plays for " + name);
        if (asked != null) try {
            // A half-made decision is finished by the computer, not thrown away.
            var fight = p.getGame().getPhaseHandler().getCombat();
            if (asked instanceof InputPassPriority chance) chance.restartPrompt();
            else if (asked instanceof InputAttack && fight != null) brain.declareAttackers(p, fight);
            else if (asked instanceof InputBlock && fight != null) brain.declareBlockers(p, fight);
        } catch (RuntimeException odd) {
            odd.printStackTrace();
        }
        if (asked instanceof InputPassPriority || asked instanceof InputAttack || asked instanceof InputBlock) c.getInputQueue().clearInputs();
        else letGo();
        Table.others(this);
    }

    /** A prompt meant for someone who has left. Some can't simply be dropped, such as a trigger that needs a target, so they get the plainest answer. */
    void letGo() {
        if (gone && !person && !out && stopped()) release();
    }

    private void release() {
        PlayerControllerHuman c = hand();
        Input asked = c.getInputQueue().getInput();
        Selection s = getSelection();
        List<TrackableObject> offered = new ArrayList<>();
        for (CardView v : s.cards()) offered.add(v);
        for (TrackableObject t : s.targets()) offered.add(t);
        if (cancelOn && !name(asked).contains("Mulligan")) c.selectButtonCancel();
        else if (okOn) c.selectButtonOk();
        else if (offered.isEmpty()) c.getInputQueue().clearInputs();
        else {
            TrackableObject any = offered.get(ThreadLocalRandom.current().nextInt(offered.size()));
            if (any instanceof CardView v) c.selectCard(v, null, null);
            else if (any instanceof PlayerView p) c.selectPlayer(p, null);
            else if (any instanceof StackItemView item) c.selectStackItem(item);
        }
    }

    /** Hands the seat to a person, either the one who had it before or someone new. Runs only while the game stands still. */
    private void toPerson(String who) {
        Player p = body();
        var game = p.getGame();
        PlayerControllerHuman c = hand();
        if (c == null) {
            if (p.hasLost()) return;
            c = new PlayerControllerHuman(game, p, new LobbyPlayerHuman(who));
            c.setGui(this);
            setGameView(null);
            setGameView(game.getView());
            setOriginalGameController(p.getView(), c);
            game.subscribeToEvents(new FControlGameEventHandler(c));
            game.subscribeToEvents(c.getYieldController());
            openView(new TrackableCollection<>(List.of(p.getView())));
        }
        synchronized (this) {
            known.clear();
            replies.clear();
            current = new Prompt(current.number + 1, null);
            pressed = null;
            conceding = abandoned = backedOut = away = false;
            gone = false;
        }
        if (!who.equals(name)) Table.story.note(who + " takes over from " + name);
        else if (!person) Table.story.note(name + " is back");
        name = who;
        person = true;
        if (!p.hasLost() && !game.isGameOver()) settled();
        Table.company();
        later();
        Table.others(this);
    }

    /** Puts the right player and name back on the seat, also after the whole table went back in time. */
    void settled() {
        Player p = body();
        replies.clear();
        abandoned = backedOut = false;
        if (hand() != null) hand().getYieldController().setAutoPassUntilEndOfTurn(false);
        if (p.hasLost()) return;
        if (person || brain != null) p.dangerouslySetController(person ? hand() : brain);
        if (!p.getName().equals(name)) p.setName(name);
        later();
    }

    /** Wake priority for a rewind. Pending choices must finish with the player's own answer. */
    void stepAside() {
        if (!Table.rewind.due() || open != null || !stopped()) return;
        if (hand().getInputQueue().getInput() instanceof InputPassPriority chance) clicks.execute(() -> {
            if (Table.rewind.due() && open == null && Table.quiet() && waiting(hand(), chance)) chance.restartPrompt();
        });
    }

    /** The game is waiting for an answer from this seat. Its thread makes the changes at the table in the meantime. */
    void nudge() { if (open != null) replies.add(new String[]{"swap", ""}); }

    // ------------------------------------------------------------ Telling the window what is going on

    boolean asking() { return !gone && !out && !Table.over && (busy || open != null); }
    int who() { return me == null ? 0 : Look.id(me); }

    void interruptPass() {
        if (!gone && hand() != null) hand().getYieldController().setAutoPassUntilEndOfTurn(false);
    }

    /** Prompt, buttons and board change separately. Wait for them to settle, then send one picture. */
    void later() {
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
        if (input != current.input) {
            current = new Prompt(current.number + 1, input);
            if (input instanceof InputPassPriority) {
                chances++;
                agreed = 0;
            }
            pressed = null;
            shortOf = 0;
        }
        if (abandoned && input instanceof InputPassPriority && waiting(c, input)) {
            abandoned = false;
            // A free spell without targets never asked for anything that could be cancelled, so take the whole step back.
            if (!backedOut) clicks.execute(() -> {
                if (waiting(c, input) && c.tryUndoLastAction()) Table.story.unsay(me.getName());
                later();
            });
            if (!backedOut) return;
        }
        LifePayment life = LifePayment.read(input);
        if (input != null && press(c, input, g, life)) return;
        if (busy != (input != null)) {
            busy = input != null;
            Table.others(this);
        }
        Set<String> before = new HashSet<>(known);
        try {
            Look look = new Look(this, known);
            Selection s = getSelection();
            StringBuilder b = new StringBuilder(look.board(g, me));
            b.append(",\"n\":").append(current.number).append(",\"input\":").append(Look.q(input == null ? "" : name(input)));
            if (input != null) {
                if (input instanceof InputPassPriority && priced != current.number) {
                    // Working out costs touches the game, so it waits its turn with the clicks, while the game waits for this seat.
                    priced = current.number;
                    clicks.execute(() -> {
                        if (!waiting(c, input) || !Table.quiet()) return;
                        price(c);
                        later();
                    });
                }
                b.append(",\"text\":").append(Look.q(Look.clean(text, subject))).append(",\"ok\":").append(Look.q(okOn ? okLabel : "")).append(",\"cancel\":").append(Look.q(cancelOn ? cancelLabel : ""));
                b.append(",\"undo\":").append(c.canUndoLastAction());
                if (optional(input)) b.append(",\"optional\":true");
                if (life != null) b.append(",\"lifePayment\":{\"reserved\":").append(life.reserved())
                        .append(",\"available\":").append(life.available())
                        .append(",\"blocked\":").append(life.symbol() && !life.available()).append('}');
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
    private boolean press(PlayerControllerHuman c, Input input, GameView g, LifePayment life) {
        Object key = null;
        if (abandoned && cancelOn && !(input instanceof InputPassPriority)) {
            if (input != pressed) {
                pressed = input;
                backedOut = true;
                clicks.execute(() -> {
                    if (waiting(c, input)) c.selectButtonCancel();
                });
            }
            return true;
        }
        if (input instanceof InputPassPriority && !full && !Table.combos.responding(who())) {
            StackItemView top = g.peekStack();
            // Your own spells resolve by themselves. Other people's wait only if you could answer.
            if (top != null && (me.equals(top.getActivatingPlayer()) || !me.hasAvailableActions())) key = input;
        } else if (input instanceof InputPayMana && autoPay && okOn && !optional(input)
                && (life == null || !life.available())) key = text + okLabel;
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

    /** A cost that comes up while something resolves, such as Rhystic Study's. Paying it is a choice, so it is never paid without asking. */
    private boolean optional(Input input) {
        return input instanceof InputPayMana && hand().getGame().getStack().isResolving() && (subject == null || agreed != Look.id(subject));
    }

    private static final java.util.regex.Pattern COST = java.util.regex.Pattern.compile("Pay Mana Cost:\\s*(\\{.*\\})");

    private void settleUp(boolean pays) {
        var cost = COST.matcher(text);
        if (optional(hand().getInputQueue().getInput()) && subject != null && cost.find())
            Table.story.note(name + (pays ? " pays " : " doesn't pay ") + cost.group(1) + " for " + subject.getCurrentState().getName());
    }

    /** Where Arena would stop: your main phases, after blocks, when you are attacked, and just before your turn. */
    @Override
    public boolean isUiSetToSkipPhase(PlayerView turn, PhaseType phase) {
        if (gone) return true;
        if (full || Table.combos.responding(who())) return false;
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
        // What was aimed at in an attempt that was taken back must not raise the price.
        if (sa.usesTargeting()) sa.clearTargets();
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

    private void plan(int id, Input input) {
        PlayerControllerHuman c = hand();
        if (!waiting(c, input)) return;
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
    boolean stopped() { return Table.quiet() && getGameView() != null && hand() != null && waiting(hand(), hand().getInputQueue().getInput()); }

    void giveUp() {
        if (out) return;
        out = true;
        hand().concede();
        later();
    }

    /** Waits behind the clicks, so nothing else is touching the game. */
    void inTurn(Runnable work) { clicks.execute(work); }

    /** How many words each click needs after the seat number. */
    private static final Map<String, Integer> NEEDS = Map.ofEntries(Map.entry("card", 1), Map.entry("player", 1), Map.entry("item", 1), Map.entry("attack", 2), Map.entry("retreat", 1), Map.entry("block", 2),
        Map.entry("unblock", 1), Map.entry("mana", 1), Map.entry("plan", 1), Map.entry("auto", 1), Map.entry("full", 1), Map.entry("stops", 2), Map.entry("reply", 2), Map.entry("away", 1), Map.entry("rewind", 1), Map.entry("vote", 1));

    void receive(String[] w) {
        if (w.length - 2 < NEEDS.getOrDefault(w[1], 0)) return;
        // Only the server or the host sends these three.
        if (w[1].equals("stand")) {
            gone = true;
            replies.add(new String[]{"leave", ""});
            Table.swaps.add(this::toComputer);
            return;
        }
        if (w[1].equals("sit")) {
            String who = w.length > 2 && !w[2].isBlank() ? w[2] : name;
            Table.swaps.add(() -> toPerson(who));
            return;
        }
        if (w[1].equals("away")) {
            away = w[2].equals("1");
            return;
        }
        if (gone) return;
        if (w[1].equals("rewind")) {
            Table.rewind.ask(this, Integer.parseInt(w[2]));
            return;
        }
        if (w[1].equals("vote")) {
            Table.rewind.answer(this, w[2].equals("1"));
            return;
        }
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
            conceding = true;
            Table.leaving.add(this);
            replies.add(new String[]{"leave", ""});
            return;
        }
        Prompt prompt = open == null ? current : null;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(150);
        clicks.execute(() -> {
            try {
                if (gone || out || conceding) return;
                switch (w[1]) {
                    case "auto", "full", "stops", "state" -> { } // No game mutation.
                    case "plan" -> {
                        // Hover previews should never hold up an actual click.
                        if (prompt == null || prompt != current || !(prompt.input instanceof InputPassPriority) || !Table.quiet()) return;
                        plan(Integer.parseInt(w[2]), prompt.input);
                        return;
                    }
                    default -> {
                        int at = 2 + NEEDS.getOrDefault(w[1], 0);
                        if (w.length > at) origin.set(Integer.parseInt(w[at]));
                        else if (prompt != null) origin.set(prompt.number);
                        if (!ready(w, prompt, deadline)) return;
                        // Passing priority does not break a run of triggered abilities.
                        if (!(prompt.input instanceof InputPassPriority && w[1].equals("ok"))) Table.pace.reset();
                    }
                }
                click(w);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                t.printStackTrace();
                refuse("");
            } finally {
                origin.remove();
            }
        });
    }

    // Only associate a refusal with the command being processed on this thread.
    private final ThreadLocal<Integer> origin = new ThreadLocal<>();
    void refuse(String why) {
        Integer n = origin.get();
        Table.send(number, "refused", "\"text\":" + Look.q(why) + (n == null ? "" : ",\"n\":" + n));
    }

    /** A batch can select several cards in one prompt. Never carry it across a prompt change. */
    private boolean ready(String[] w, Prompt prompt, long deadline) throws InterruptedException {
        int at = 2 + NEEDS.getOrDefault(w[1], 0);
        boolean matches = prompt != null && prompt.input != null
                && (w.length <= at || Integer.parseInt(w[at]) == prompt.number) && switch (w[1]) {
            case "attack", "retreat" -> prompt.input instanceof InputAttack;
            case "block", "unblock" -> prompt.input instanceof InputBlock;
            case "end" -> prompt.input instanceof InputPassPriority;
            case "mana" -> prompt.input instanceof InputPayMana;
            default -> true;
        };
        while (matches && prompt == current && open == null && !Table.over) {
            if (gone || out || conceding) return false;
            if (Table.quiet()) {
                if (waiting(hand(), prompt.input) && prompt == current) return true;
                break;
            }
            // Count time spent behind other clicks too, so a burst only waits once for a busy worker.
            if (System.nanoTime() - deadline >= 0) {
                refuse("Still finishing the last action. Please try again.");
                later();
                return false;
            }
            Thread.sleep(5);
        }
        refuse("That choice has changed. Check the current prompt.");
        later();
        return false;
    }

    private void click(String[] w) {
        PlayerControllerHuman c = hand();
        switch (w[1]) {
            case "ok" -> {
                Input asked = c.getInputQueue().getInput();
                if (asked instanceof InputConfirm) agreed = subject != null ? Look.id(subject) : asker(asked) == null ? 0 : Look.id(asker(asked));
                settleUp(true);
                c.selectButtonOk();
            }
            case "cancel" -> {
                settleUp(false);
                c.selectButtonCancel();
            }
            case "end" -> {
                if (Table.combos.responding(who())) {
                    refuse("A combo needs your decision. Respond or pass.");
                    return;
                }
                c.getYieldController().setAutoPassUntilEndOfTurn(true);
                if (c.getInputQueue().getInput() instanceof InputPassPriority) c.selectButtonOk();
            }
            case "undo" -> {
                boolean tapped = !c.getPlayer().getManaPool().isEmpty();
                if (!c.tryUndoLastAction()) refuse("There is nothing to take back.");
                else if (!tapped) Table.story.unsay(me.getName());
            }
            case "card" -> {
                Card selected = card(Integer.parseInt(w[2]));
                CardView v = selected == null ? null : selected.getView();
                if (v != null && short_(c, selected)) return;
                String before = text;
                if (v == null || !c.selectCard(v, null, null)) {
                    // Taking back a target also counts as "not selected". Only speak up when something was wrong.
                    int why = text.indexOf(" - Cannot");
                    if (why >= 0) refuse(text.substring(why + 3));
                    else if (text.equals(before)) refuse("");
                }
            }
            case "player" -> {
                PlayerView target = player(w[2]);
                if (target == null) refuse("That player isn't available.");
                else {
                    if (target.equals(me)) LifePayment.refreshPlan(c.getInputQueue().getInput());
                    c.selectPlayer(target, null);
                }
            }
            case "item" -> {
                for (StackItemView s : getGameView().getStack()) if (Look.id(s) == Integer.parseInt(w[2]) || s.getSourceCard() != null && Look.id(s.getSourceCard()) == Integer.parseInt(w[2])) {
                    c.selectStackItem(s);
                    return;
                }
                refuse("That item is no longer on the stack.");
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
            case "mana" -> {
                LifePayment.refreshPlan(c.getInputQueue().getInput());
                c.useMana(w[2].equals("C") ? (byte) forge.card.mana.ManaAtom.COLORLESS : forge.card.MagicColor.fromName(w[2]));
            }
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

    /** Says so when a card can't be paid for, instead of leaving it half cast. Playing it again goes ahead, for mana Forge can't foresee. */
    private boolean short_(PlayerControllerHuman c, Card card) {
        if (!(c.getInputQueue().getInput() instanceof InputPassPriority) || card == null || card.isLand() || !autoPay || shortOf == card.getId() + 1 || card.isInZone(ZoneType.Battlefield)) return false;
        for (CardView v : getSelection().actionable()) if (v.getId() == card.getId()) return false;
        // A mana-only estimate can reject a legal cast before Forge asks how to pay.
        if (LifePayment.hasAlternative(card.getManaCost(), c.getPlayer())) return false;
        if (card.getAllPossibleAbilities(c.getPlayer(), true).isEmpty()) return false;
        boolean[] payable = {false};
        Player p = c.getPlayer();
        asComputer(p, () -> {
            for (SpellAbility sa : card.getAllPossibleAbilities(p, true)) {
                sa.setActivatingPlayer(p);
                if (sa.usesTargeting()) sa.clearTargets();
                payable[0] |= ComputerUtilMana.canPayManaCost(sa, p, 0, false);
            }
        });
        if (payable[0]) {
            refuse(card.getCurrentState().getName() + " has nothing to target right now.");
            return true;
        }
        shortOf = card.getId() + 1;
        refuse("You can't pay for " + card.getCurrentState().getName() + " right now. Play it again to tap mana yourself.");
        return true;
    }

    private static void read(Set<Integer> into, String list) {
        into.clear();
        for (String s : list.split(",")) if (!s.isBlank()) into.add(Integer.parseInt(s));
    }

    // ------------------------------------------------------------ Questions

    /** Sends a question and waits. Someone who has left gives the smallest legal answer. */
    private String question(String type, String title, CardView about, String fallback, Function<Look, String> body) {
        final int n;
        if (gone || out || conceding || abandoned) return fallback;
        Table.pace.reset();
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
        Table.others(this);
        try {
            while (!gone && !conceding) {
                String[] r = replies.take();
                if (r[0].equals("swap")) Table.swap();
                if (r[0].equals(Integer.toString(n))) return r[1];
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            if (open == send) open = null;
            Table.others(this);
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
        int[] places = numbers(answer);
        List<T> picked = new ArrayList<>();
        // Every answer has to be one of the options, and each can be picked once.
        boolean fair = places != null && places.length >= least && places.length <= most && Arrays.stream(places).distinct().count() == places.length;
        if (fair) for (int i : places) {
            if (i < 0 || i >= from.size()) fair = false;
            else picked.add(from.get(i));
        }
        return fair ? picked : new ArrayList<>(from.subList(0, least));
    }

    /** Reads "3,1,4". Anything else is null. */
    private static int[] numbers(String list) {
        try {
            return Arrays.stream(list.split(",")).filter(s -> !s.isBlank()).mapToInt(s -> Integer.parseInt(s.trim())).toArray();
        } catch (NumberFormatException nonsense) {
            return null;
        }
    }

    private boolean yes(String title, CardView about, String yes, String no) {
        boolean fine = ask("confirm", title, about, List.of(yes, no), 1, 1, null).get(0).equals(yes);
        if (fine && about != null) agreed = Look.id(about);
        return fine;
    }

    @Override
    public SpellAbilityView getAbilityToPlay(CardView host, List<SpellAbilityView> list, ITriggerEvent e) {
        if (list.isEmpty()) return null;
        if (list.size() == 1 && !list.get(0).promptIfOnlyPossibleAbility()) return list.get(0);
        List<SpellAbilityView> r = ask("ability", "Choose an Ability", host, list, 0, 1, null);
        return r.isEmpty() ? null : r.get(0);
    }

    /** Shares out numbers. Each row has a least amount, and all of them must add up to the total. */
    private int[] share(String title, CardView about, int total, List<Object> rows, int[] lethal, int least, int[] start, boolean trample) {
        StringJoiner given = new StringJoiner(",");
        for (int n : start) given.add(Integer.toString(n));
        String answer = question("share", title, about, given.toString(), look -> {
            StringJoiner j = new StringJoiner(",", "[", "]"), k = new StringJoiner(",", "[", "]");
            for (Object o : rows) j.add(look.thing(o, null));
            for (int n : lethal) k.add(Integer.toString(n));
            return "\"total\":" + total + ",\"least\":" + least + ",\"start\":[" + given + "],\"lethal\":" + k + ",\"options\":" + j;
        });
        int[] given2 = numbers(answer);
        if (given2 == null || given2.length != rows.size()) return start;
        long sum = 0;
        for (int n : given2) {
            if (n < least || n > total) return start;
            sum += n;
        }
        // Trample reaches the player only after every blocker has lethal damage.
        int last = given2.length - 1;
        if (trample && given2[last] > 0) for (int i = 0; i < last; i++) if (given2[i] < lethal[i]) return start;
        return sum == total ? given2 : start;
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
        int[] out = rows.size() == 1 || !touch && lethal[0] >= damage && !overrideOrder ? start : share("Assign Combat Damage", attacker, damage, rows, lethal, 0, start, through && !overrideOrder);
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
        int[] out = share("Divide " + amount + " " + label, source, amount, rows, new int[rows.size()], atLeastOne ? 1 : 0, start, false);
        Map<Object, Integer> result = new LinkedHashMap<>();
        for (int i = 0; i < out.length; i++) result.put(rows.get(i), out[i]);
        return result;
    }

    private Integer amount(String title, int min, int max) {
        if (max <= min || abandoned) return min;
        // The choices made while casting can be backed out of, and the spell goes back.
        boolean casting = title.matches("(?s)Choose .+ for .+") && !hand().getGame().getStackZone().isEmpty();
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
        String r = question("number", title, subject, Integer.toString(min), look -> "\"min\":" + min + ",\"max\":" + most + ",\"start\":" + first + ",\"back\":" + casting);
        if (casting && r.equals("back")) return null;
        int[] n = numbers(r);
        return n == null || n.length != 1 ? Integer.valueOf(min) : Integer.valueOf(Math.max(min, Math.min(most, n[0])));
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
        CardView about = subjectFor(from);
        if (about != null && title.contains("Choose a mode")) return modes(title, about, from, min, max);
        return ask("choose", title, about, from, min, max, label == null ? null : label::apply);
    }

    private static final java.util.regex.Pattern SEVERAL = java.util.regex.Pattern.compile("[Cc]hoose (up to )?(two|three|four|five)");

    /** Which of several modes is being picked, such as "Choose two: first choice". */
    private static String ordinal(CardView card, int n) {
        String text = card.getCurrentState().getOracleText();
        var many = SEVERAL.matcher(text == null ? "" : text);
        if (!many.find()) return n > 1 ? "Choice " + n : "";
        String[] names = {"first", "second", "third", "fourth", "fifth"};
        return "Choose " + many.group(2) + ": " + names[Math.min(n, 5) - 1] + " choice";
    }

    /** One mode of a spell. Before the first one is picked the spell can still be taken back. */
    private <T> List<T> modes(String title, CardView about, List<T> from, int min, int max) {
        if (modeCard != about.getId() || modePrompt != chances) {
            modeCount = 0;
            modesPicked = "";
        }
        modeCard = about.getId();
        modePrompt = chances;
        Card spell = card(Look.id(about));
        boolean back = modeCount++ == 0 && min == 1 && spell != null && spell.isInZones(List.of(ZoneType.Stack, ZoneType.Hand, ZoneType.Command)) && spell.getManaCost().getCMC() > 0;
        List<T> picked = ask(back ? "mode" : "choose", title + "\n" + ordinal(about, modeCount) + (modesPicked.isEmpty() ? "" : "\nSo far: " + modesPicked), about, from, back ? 0 : min, max, null);
        if (picked.isEmpty() && back && !conceding && !gone && !out) {
            backedOut = false;
            abandoned = true;
            return new ArrayList<>(from.subList(0, 1));
        }
        for (T one : picked) if (one instanceof SpellAbilityView s) modesPicked += (modesPicked.isEmpty() ? "" : " ") + Look.clean(s.getDescription(), about);
        return picked.isEmpty() && min > 0 ? new ArrayList<>(from.subList(0, 1)) : picked;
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

    @Override public void openView(TrackableCollection<PlayerView> mine) { me = mine.iterator().next(); setCurrentPlayer(me); Table.attend(); }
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
