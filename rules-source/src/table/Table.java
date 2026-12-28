package table;

import com.google.common.eventbus.Subscribe;
import forge.LobbyPlayer;
import forge.ai.LobbyPlayerAi;
import forge.card.CardDb;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.deck.io.DeckSerializer;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.GameState;
import forge.game.GameType;
import forge.game.event.*;
import forge.game.phase.PhaseType;
import forge.game.zone.ZoneType;
import forge.game.player.RegisteredPlayer;
import forge.gamemodes.match.HostedMatch;
import forge.gui.GuiBase;
import forge.GuiDesktop;
import forge.gui.interfaces.IGuiGame;
import forge.item.PaperCard;
import forge.localinstance.properties.ForgeConstants;
import forge.localinstance.skin.FSkinProp;
import forge.localinstance.skin.ISkinImage;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.player.GamePlayerUtil;
import forge.player.LobbyPlayerHuman;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Runs one Commander game on Forge and talks to the game window over a local socket.
 * Each line in is tab separated. Each line out is one JSON object.
 */
public final class Table {
    private static BufferedWriter out;
    static final List<Seat> seats = new ArrayList<>();
    static HostedMatch match;
    static volatile float speed = 1;
    static volatile boolean over;
    private static boolean dev;

    static synchronized void send(int seat, String kind, String body) {
        try {
            out.write("{\"seat\":" + seat + ",\"kind\":\"" + kind + "\"" + (body.isEmpty() ? "" : "," + body) + "}\n");
            out.flush();
        } catch (IOException gone) {
            System.exit(0);
        }
    }

    public static void main(String[] args) throws Exception {
        // The window hands over a port and a password, so nothing else on this computer can join in.
        Socket socket = new Socket("127.0.0.1", Integer.parseInt(args[0]));
        socket.setTcpNoDelay(true);
        out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), 1 << 16);
        out.write(args[1] + "\n");
        out.flush();
        String home = new File(args[2]).getAbsolutePath().replace(File.separatorChar, '/') + "/";
        dev = args.length > 3 && args[3].equals("dev");
        prepare(home, true);
        send(0, "ready", "");
        listen(socket);
        System.exit(0);
    }

    /** Starts Forge on the card files in this folder, with its own settings and log beside them. */
    static void prepare(String home, boolean lazy) throws IOException {
        folder = home;
        // Forge keeps its settings in this folder, not among the player's own files.
        try (FileWriter profile = new FileWriter(home + "forge.profile.properties")) {
            profile.write("userDir=" + home + "data/\ncacheDir=" + home + "data/cache/\n");
        }
        PrintStream log = new PrintStream(new FileOutputStream(home + "engine.log"), true, StandardCharsets.UTF_8);
        System.setOut(log);
        System.setErr(log);
        GuiBase.setInterface(new GuiDesktop() {
            @Override public String getAssetsDir() { return home; }
            @Override public void showBugReportDialog(String title, String text, boolean exit) {
                for (Seat s : seats) if (!s.empty()) send(s.number, "notice", "\"text\":" + Look.q("Something went wrong in this match. If it stops responding, leave the table and start again."));
            }
            // Trophies would need Forge's own artwork.
            @Override public ISkinImage createLayeredImage(PaperCard card, FSkinProp background, String overlay, float opacity) { return null; }
        });
        FModel.initialize(null, p -> {
            p.setPref(FPref.LOAD_CARD_SCRIPTS_LAZILY, lazy);
            p.setPref(FPref.UI_LANGUAGE, "en-US");
            p.setPref(FPref.PLAYER_NAME, "Player");
            for (FPref off : new FPref[]{FPref.UI_ENABLE_SOUNDS, FPref.UI_ENABLE_MUSIC, FPref.UI_RECORD_REPLAYS, FPref.UI_SELECT_FROM_CARD_DISPLAYS,
                FPref.UI_DETAILED_SPELLDESC_IN_PROMPT, FPref.YIELD_AUTO_PASS_NO_ACTIONS, FPref.UI_ANTE, FPref.UI_RANDOM_FOIL}) p.setPref(off, false);
            for (FPref on : new FPref[]{FPref.UI_SHOW_ACTIONABLE_HIGHLIGHTS, FPref.UI_SHOW_AUTOTAP_PREVIEW, FPref.YIELD_SKIP_PHASE_DELAY, FPref.YIELD_SKIP_RESOLVE_DELAY}) p.setPref(on, true);
            p.setPref(FPref.UI_MATCHES_PER_GAME, "1");
            p.setPref(FPref.YIELD_AVAILABLE_ACTIONS_BUDGET_MS, "1500");
            return null;
        });
    }

    private static void listen(Socket socket) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        List<RegisteredPlayer> players = new ArrayList<>();
        Map<RegisteredPlayer, IGuiGame> screens = new HashMap<>();
        Deck deck = null;
        Set<String> names = new HashSet<>();
        String line;
        try {
            while ((line = in.readLine()) != null) {
                String[] w = line.split("\t", -1);
                switch (w[0]) {
                    case "quit" -> System.exit(0);
                    case "pace" -> speed = Math.max(0.65f, Math.min(4, Float.parseFloat(w[1])));
                    case "speed" -> {
                        speed = Math.max(0.1f, Float.parseFloat(w[1]));
                        // Computer players think harder at normal speed. The fast settings skip the deep search.
                        think(!light && speed < 1.5f);
                    }
                    // A shared server has no processor to spare for deep thought.
                    case "light" -> {
                        light = true;
                        think(false);
                    }
                    // player <human|ai> <name>, then its cards
                    case "player" -> {
                        deck = new Deck(w[2]);
                        String name = w[2];
                        for (int n = 2; !names.add(name); n++) name = w[2] + " " + n;
                        LobbyPlayer who = w[1].equals("human") ? new LobbyPlayerHuman(name) : GamePlayerUtil.createAiPlayer(name, 0);
                        final Deck cards = deck;
                        pending.add(new Object[]{who, cards});
                    }
                    case "precon" -> {
                        Deck made = DeckSerializer.fromFile(new File(ForgeConstants.RES_DIR + "quest/commanderprecons/" + new File(w[1]).getName()));
                        for (var part : made) deck.putSection(part.getKey(), part.getValue());
                    }
                    // card <quantity> <commanders among them> <name> <set> <number>
                    case "card" -> {
                        int quantity = Integer.parseInt(w[1]), leaders = Integer.parseInt(w[2]);
                        PaperCard card = find(w[3], w[4], w[5]);
                        if (card == null) send(0, "missing", "\"player\":" + pending.size() + ",\"name\":" + Look.q(w[3]));
                        else {
                            if (leaders > 0) deck.getOrCreate(DeckSection.Commander).add(card, leaders);
                            if (quantity > leaders) deck.getMain().add(card, quantity - leaders);
                        }
                    }
                    case "begin" -> {
                        for (Object[] p : pending) {
                            RegisteredPlayer r = RegisteredPlayer.forCommander((Deck) p[1]);
                            r.setPlayer((LobbyPlayer) p[0]);
                            players.add(r);
                            // Computers have a seat too, so a person can take it over later.
                            boolean person = p[0] instanceof LobbyPlayerHuman;
                            Seat seat = new Seat(seats.size() + 1, ((LobbyPlayer) p[0]).getName(), !person);
                            seats.add(seat);
                            if (person) screens.put(r, seat);
                        }
                        match = new HostedMatch();
                        match.setEndGameHook(() -> {
                            over = true;
                            for (Seat s : seats) s.now();
                        });
                        company();
                        watchLeavers();
                        match.startMatch(GameType.Commander, EnumSet.of(GameType.Commander), players, screens);
                    }
                    // combo <id> <cards> <kinds of cards> <what it makes> <details>, at any time
                    case "combo" -> {
                        try {
                            combos.add(w);
                        } catch (RuntimeException odd) {
                            odd.printStackTrace();
                        }
                    }
                    case "cost" -> { if (dev) System.err.println("REWIND " + rewind.cost()); }
                    // Test runs only: replaces the whole board with a written-out position.
                    case "setup" -> {
                        if (dev) {
                            Board state = new Board();
                            state.parse(Arrays.asList(w[1].split("\\|\\|")));
                            seats.get(0).inTurn(() -> {
                                // Forge's own setup tool trips over a few cards in the players' decks. Say so instead of stalling.
                                try {
                                    state.applyGameOnThread(match.getGame());
                                    send(1, "fx", "\"type\":\"setup\"");
                                } catch (RuntimeException e) {
                                    e.printStackTrace();
                                    send(1, "notice", "\"text\":\"BOARD FAILED\"");
                                }
                            });
                        }
                    }
                    default -> {
                        int seat = Integer.parseInt(w[0]);
                        try {
                            if (seat > 0 && seat <= seats.size() && w.length > 1) seats.get(seat - 1).receive(w);
                        } catch (RuntimeException odd) {
                            // A message that makes no sense must never stop the match for everyone else.
                            odd.printStackTrace();
                        }
                    }
                }
            }
        } catch (IOException closed) {
            // The window has gone, so the game goes with it.
        }
    }

    /** Listens from the moment the first seat opens, so the log and the count of mulligans include the opening hands. */
    static synchronized void attend() {
        if (match.getGame() == null || match.getGame() == heard) return;
        heard = match.getGame();
        heard.subscribeToEvents(pace);
    }

    private static Game heard;
    static final Pace pace = new Pace();
    static final Story story = new Story();
    static final Rewind rewind = new Rewind();
    static final Combos combos = new Combos();

    /** With other people around, only the last step can be taken back without asking. */
    static void company() {
        long people = seats.stream().filter(s -> !s.empty()).count();
        FModel.getPreferences().setPref(FPref.UI_UNDO_MODE, people > 1 ? ForgeConstants.UNDO_MODE_SINGLE : ForgeConstants.UNDO_MODE_FREE);
    }

    /** Tells everyone else at the table that this person has started or stopped deciding. */
    static void others(Seat me) {
        for (Seat s : seats) if (s != me) s.later();
    }

    /** People who have given up. Each is taken out only while the game stands still, never in the middle of something. */
    static final Queue<Seat> leaving = new java.util.concurrent.ConcurrentLinkedQueue<>();

    /** People and computers taking over from each other. That can also happen while the game waits for an answer. */
    static final Queue<Runnable> swaps = new java.util.concurrent.ConcurrentLinkedQueue<>();

    private static java.util.concurrent.ThreadPoolExecutor workers;

    /** Tapping for mana runs beside a prompt, on a thread of its own. Nothing else may touch the game until that is done. */
    static boolean quiet() {
        try {
            if (workers == null) {
                var pool = forge.util.ThreadUtil.class.getDeclaredField("gameThreadPool");
                pool.setAccessible(true);
                workers = (java.util.concurrent.ThreadPoolExecutor) pool.get(null);
            }
            return workers.getActiveCount() < 2;
        } catch (ReflectiveOperationException | ClassCastException e) {
            return true;
        }
    }

    private static void settle() {
        for (Seat s = leaving.poll(); s != null; s = leaving.poll()) {
            s.giveUp();
            rewind.forget();
        }
        swap();
    }

    static void swap() {
        for (Runnable r = swaps.poll(); r != null; r = swaps.poll()) {
            try {
                r.run();
            } catch (RuntimeException odd) {
                odd.printStackTrace();
            }
        }
    }

    private static void watchLeavers() {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    return;
                }
                rewind.check();
                if (rewind.due()) for (Seat s : seats) s.stepAside();
                for (Seat s : seats) if (s.empty() && s.stopped()) s.inTurn(s::letGo);
                if (leaving.isEmpty() && swaps.isEmpty()) continue;
                boolean still = false;
                for (Seat s : seats) if (s.stopped()) {
                    s.inTurn(() -> {
                        if (s.stopped()) settle();
                    });
                    still = true;
                    break;
                }
                if (!still) for (Seat s : seats) s.nudge();
            }
        }, "Leavers");
        t.setDaemon(true);
        t.start();
    }

    private static final class Board extends GameState {
        @Override public void applyGameOnThread(Game game) { super.applyGameOnThread(game); }
    }

    private static boolean light;

    private static void think(boolean hard) {
        FModel.getPreferences().setPref(FPref.MATCH_AI_FLAT_MONTE_CARLO, hard);
        if (match != null && match.getGame() != null) match.getGame().AI_FLAT_MONTE_CARLO = hard;
    }

    private static final List<Object[]> pending = new ArrayList<>();
    private static Map<String, String> plain;
    private static String folder;

    /** The printing asked for, any printing of that name, or a card whose name differs only in accents and punctuation. */
    static PaperCard find(String name, String set, String number) {
        String front = name.contains(" // ") ? name.split(" // ")[0] : name;
        for (String title : new String[]{name, front}) {
            FModel.getMagicDb().attemptToLoadCard(title);
            CardDb db = FModel.getMagicDb().getCommonCards();
            PaperCard card = null;
            if (!set.isEmpty() && !number.isEmpty()) card = db.getCard(title, set.toUpperCase(), number);
            if (card == null) card = db.getCard(title);
            if (card == null) card = FModel.getMagicDb().getVariantCards().getCard(title);
            if (card != null) return card;
        }
        // Perhaps it is spelled a little differently, or goes by another name on some printing.
        if (plain == null) {
            plain = new HashMap<>();
            try {
                for (String line : java.nio.file.Files.readAllLines(java.nio.file.Path.of(folder, "cards.tsv"), StandardCharsets.UTF_8)) {
                    String[] w = line.split("\t", -1);
                    plain.put(w[0], w.length > 8 && !w[8].isEmpty() ? w[8] : w[1]);
                }
            } catch (IOException missing) {
                missing.printStackTrace();
            }
        }
        String real = plain.get(Index.plain(name));
        return real == null || real.equals(name) ? null : find(real, set, number);
    }

    /** Slows the game down enough to follow. It runs on the game's own thread, so everything waits with it. */
    static final class Pace {
        private boolean hurt;
        private boolean castAbility, resolvedAbility, repeatedResolution;

        // A stack can fill before anything resolves. Give both the first cast and its
        // first result time to read, then shorten the rest until play needs a decision.
        synchronized void reset() {
            castAbility = resolvedAbility = repeatedResolution = false;
        }

        synchronized int castDelay(boolean spell) {
            if (spell) {
                reset();
                return 950;
            }
            int ms = castAbility ? 110 : 800;
            castAbility = true;
            return ms;
        }

        synchronized int resolveDelay(boolean spell, boolean fizzled) {
            if (spell || fizzled) {
                reset();
                return 260;
            }
            repeatedResolution = resolvedAbility;
            resolvedAbility = true;
            return repeatedResolution ? 80 : 260;
        }

        synchronized int damageDelay() { return repeatedResolution ? 95 : 520; }

        int phaseDelay(PhaseType phase) {
            reset();
            return switch (phase) {
                case UPKEEP, DRAW, END_OF_TURN -> 40;
                case MAIN1, MAIN2 -> 65;
                default -> 0;
            };
        }

        // The last staggered lunge reaches its target at 455 ms. Even on very
        // fast, let first strike land before normal combat uses the same actors.
        static long waitMillis(int ms, float rate, boolean firstStrike) {
            return Math.max(firstStrike ? 520L : 0L, (long) (ms / rate));
        }

        private void hold(int ms) { hold(ms, false); }

        private void hold(int ms, boolean firstStrike) {
            for (Seat s : seats) s.now();
            // Clicks also raise events. Only the game itself should wait.
            if (Thread.currentThread().getName().startsWith("Game") && speed < 50) {
                try {
                    Thread.sleep(waitMillis(ms, speed, firstStrike));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private void all(String type, String body) {
            for (Seat s : seats) if (!s.empty()) send(s.number, "fx", "\"type\":\"" + type + "\"" + (body.isEmpty() ? "" : "," + body));
        }

        @Subscribe
        public void receive(GameEvent event) {
            try {
                story.hear(event);
                rewind.hear(event);
                if (event instanceof GameEventSpellAbilityCast e) {
                    hold(castDelay(e.sa().isSpell()));
                } else if (event instanceof GameEventSpellResolved e) {
                    if (e.hasFizzled()) {
                        var card = e.spell().getHostCard();
                        all("fizzle", "\"card\":" + Look.id(card) + ",\"name\":" + Look.q(card.getCurrentState().getName()));
                    }
                    hold(resolveDelay(e.spell().isSpell(), e.hasFizzled()));
                } else if (event instanceof GameEventCardSacrificed e && e.card() != null) {
                    all("departure", "\"card\":" + Look.id(e.card()) + ",\"reason\":\"sacrifice\"");
                } else if (event instanceof GameEventCardChangeZone e && e.card() != null && e.from() != null
                        && e.to() != null && e.to().zoneType() == ZoneType.Graveyard) {
                    var zone = e.from().zoneType();
                    if (zone == ZoneType.Library || zone == ZoneType.Hand)
                        all("departure", "\"card\":" + Look.id(e.card()) + ",\"reason\":\"" + (zone == ZoneType.Hand ? "discard" : "mill") + "\"");
                } else if (event instanceof GameEventLandPlayed) {
                    reset();
                    hold(420);
                } else if (event instanceof GameEventAttackersDeclared e) {
                    if (!e.attackersMap().isEmpty()) hold(750);
                } else if (event instanceof GameEventBlockersDeclared e) {
                    if (e.blockers().values().stream().anyMatch(b -> !b.isEmpty())) hold(750);
                } else if (event instanceof GameEventCardDamaged e) {
                    hurt = true;
                    // Forge reports combat on player hits only. For cards sample the live
                    // phase here, before the next view (which may already omit the dead).
                    Game game = match.getGame();
                    PhaseType phase = game.getPhaseHandler().getPhase();
                    boolean combat = (phase == PhaseType.COMBAT_DAMAGE || phase == PhaseType.COMBAT_FIRST_STRIKE_DAMAGE)
                        && game.getStack().isEmpty() && e.source() != null && (e.source().isAttacking() || e.source().isBlocking());
                    all("hurt", "\"card\":" + Look.id(e.card()) + ",\"from\":" + Look.id(e.source()) + ",\"amount\":" + e.amount() + ",\"combat\":" + combat);
                } else if (event instanceof GameEventPlayerDamaged e) {
                    hurt = true;
                    all("hurt", "\"player\":" + Look.id(e.target()) + ",\"from\":" + Look.id(e.source()) + ",\"amount\":" + e.amount() + ",\"combat\":" + e.combat());
                } else if (event instanceof GameEventRollDie e) all("die", "\"sides\":" + e.sides() + ",\"result\":" + e.result());
                else if (event instanceof GameEventFlipCoin e) {
                    if (!e.startingToss()) all("coin", "\"heads\":" + e.heads());
                } else if (event instanceof GameEventTurnBegan) {
                    reset();
                    hold(850);
                } else if (event instanceof GameEventTurnPhase e) {
                    int delay = phaseDelay(e.phase());
                    if (delay > 0) hold(delay);
                } else if (event instanceof GameEventPlayerPriority) {
                    boolean own = Thread.currentThread().getName().startsWith("Game");
                    if (own) settle();
                    if (match.getGame() != null && match.getGame().getView() != null) {
                        story.pause(match.getGame().getView().getPlayers());
                        if (own) {
                            rewind.pause(match.getGame());
                            // Real priority now holds play until each person acts.
                            combos.check(match.getGame());
                        }
                    }
                    if (hurt) {
                        hurt = false;
                        Game game = match.getGame();
                        hold(damageDelay(), game != null && game.getPhaseHandler().getPhase() == PhaseType.COMBAT_FIRST_STRIKE_DAMAGE);
                    }
                }
            } catch (Throwable t) {
                t.printStackTrace();
            }
        }
    }
}
