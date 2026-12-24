package table;

import forge.game.Game;
import forge.game.event.*;
import forge.game.phase.PhaseHandler;
import forge.game.player.Player;
import forge.game.undo.GameMemento;
import forge.game.undo.UndoManager;

import java.util.*;

/**
 * Takes the whole table back to an earlier moment, once everyone agrees.
 * Moments are remembered on the game's own thread, each time someone is about to act, and only that thread goes back to one.
 */
final class Rewind {
    private static final int KEPT = 12;
    private static final long ANSWER_MS = 45_000;

    /** One moment. It gets a label once something happens that people may want to take back. */
    private static final class Moment {
        final int id;
        final GameMemento memento;
        final int log;
        final Story.Page page;
        final int turn;
        String label;

        Moment(int id, GameMemento memento, int log, Story.Page page, int turn) {
            this.id = id;
            this.turn = turn;
            this.memento = memento;
            this.log = log;
            this.page = page;
        }
    }

    private GameMemento.Recorder recorder = new GameMemento.Recorder();
    /** Newest first. Only moments with a label are kept here. */
    private final Deque<Moment> moments = new ArrayDeque<>();
    private Moment latest;
    private int ids, turn = -1;
    private Object place;
    private boolean stirred = true;
    // The request everyone is being asked about.
    private Moment asked, agreed;
    private Seat by;
    private long until;
    private final Set<Seat> yes = new HashSet<>();
    /** Someone who was turned down can't ask again right away. */
    private final Map<Seat, Long> patience = new HashMap<>();

    /** Something happened, so the next chance to act is worth remembering. */
    synchronized void hear(GameEvent event) {
        String what = null;
        if (event instanceof GameEventLandPlayed e) what = e.player().getName() + " plays " + Story.name(e.land());
        else if (event instanceof GameEventSpellAbilityCast e) {
            stirred = true;
            if (e.si() == null || e.si().isTrigger() || e.si().getActivatingPlayer() == null) return;
            what = e.si().getActivatingPlayer().getName() + (e.sa().isSpell() ? " casts " : " uses ") + Story.name(e.sa().getHostCard());
        } else if (event instanceof GameEventSpellResolved || event instanceof GameEventAttackersDeclared || event instanceof GameEventBlockersDeclared) stirred = true;
        if (what == null) return;
        stirred = true;
        if (latest == null || latest.label != null) return;
        latest.label = what;
        keep(latest);
    }

    /** Someone took their own last step back, so there is nothing left to go back over. */
    synchronized void unsay(String start) {
        Moment m = moments.peekFirst();
        if (m == null || !m.label.startsWith(start)) return;
        moments.removeFirst();
        m.label = null;
        if (latest == null || latest.id <= m.id) latest = m;
    }

    private void keep(Moment m) {
        if (moments.peekFirst() != m) moments.addFirst(m);
        while (moments.size() > KEPT) moments.removeLast();
    }

    /** Someone is about to act. Goes back if that was agreed, or remembers this moment. Runs on the game's thread. */
    synchronized void pause(Game game) {
        if (agreed != null) {
            back(game);
            return;
        }
        PhaseHandler now = game.getPhaseHandler();
        Player acting = now.getPriorityPlayer(), active = now.getPlayerTurn();
        if (now.getTurn() < 1 || acting == null || active == null) return;
        boolean fresh = now.getTurn() != turn;
        // Remembering takes a moment itself, so quiet steps only count when a person will stop there, or a computer may play its cards.
        Object here = List.of(now.getTurn(), String.valueOf(now.getPhase()), acting.getId());
        if (!fresh && !stirred) {
            if (here.equals(place)) return;
            Seat seat = Table.seats.get(game.getRegisteredPlayers().indexOf(acting));
            if (seat.empty() ? acting != active || !now.getPhase().isMain() : seat.isUiSetToSkipPhase(active.getView(), now.getPhase())) return;
        }
        if (full()) {
            forget();
            return;
        }
        long began = System.nanoTime();
        try {
            latest = new Moment(++ids, recorder.capture(game), game.getGameLog().size(), Table.story.page(), now.getTurn());
        } catch (RuntimeException odd) {
            odd.printStackTrace();
            forget();
            return;
        }
        spent += System.nanoTime() - began;
        taken++;
        stirred = false;
        place = here;
        if (fresh) {
            turn = now.getTurn();
            latest.label = active.getName() + "'s turn begins";
            keep(latest);
        }
    }

    /** Whether what survived the last cleanup already fills most of the memory. */
    private static boolean full() {
        for (var pool : java.lang.management.ManagementFactory.getMemoryPoolMXBeans()) {
            var left = pool.getType() == java.lang.management.MemoryType.HEAP && pool.getName().matches(".*(Tenured|Old).*") ? pool.getCollectionUsage() : null;
            if (left != null && left.getMax() > 0 && left.getUsed() > left.getMax() * 0.8) return true;
        }
        return false;
    }

    private long spent;
    private int taken;

    synchronized String cost() { return taken + " moments, " + (taken == 0 ? 0 : spent / taken / 1000) + " µs each, " + (recorder.liveBytes() >> 20) + " MB"; }

    /** Someone gave up, or memory is short. Nothing before this can be brought back. */
    synchronized void forget() {
        moments.clear();
        latest = asked = agreed = null;
        recorder = new GameMemento.Recorder();
        stirred = true;
    }

    private void back(Game game) {
        Moment m = agreed;
        agreed = null;
        if (!game.getUndoManager().rollbackTo(game, new UndoManager.Mark(m.memento, m.log))) {
            // Half a rewind can't be trusted, and it has already said why in the log.
            m.memento.problems.clear();
            forget();
        }
        while (!moments.isEmpty() && moments.peekFirst().id > m.id) moments.removeFirst();
        latest = m;
        turn = game.getPhaseHandler().getTurn();
        place = List.of(turn, String.valueOf(game.getPhaseHandler().getPhase()), game.getPhaseHandler().getPriorityPlayer().getId());
        stirred = false;
        Table.story.turn(m.page, m.label.endsWith("turn begins") ? "The table goes back to when " + m.label : "The table goes back to before " + m.label);
        // This moment is ahead of us again, so it waits for its next label.
        if (!m.label.endsWith("turn begins")) {
            moments.remove(m);
            m.label = null;
        }
        for (Seat s : Table.seats) s.settled();
    }

    // ------------------------------------------------------------ Asking the table

    synchronized void ask(Seat who, int id) {
        if (asked != null || agreed != null || Table.over) return;
        if (!who.votes()) {
            who.refuse("Only players still in the game can ask for that.");
            return;
        }
        if (System.currentTimeMillis() < patience.getOrDefault(who, 0L)) {
            who.refuse("They just said no. Wait a little before you ask again.");
            return;
        }
        for (Moment m : moments) if (m.id == id) {
            asked = m;
            by = who;
            until = System.currentTimeMillis() + ANSWER_MS;
            yes.clear();
            yes.add(who);
            count();
            tell();
            return;
        }
        who.refuse("That moment is too long ago now.");
    }

    synchronized void answer(Seat who, boolean fine) {
        if (asked == null || !who.votes()) return;
        if (fine) yes.add(who);
        else {
            asked = null;
            if (who != by) patience.put(by, System.currentTimeMillis() + 20_000);
            for (Seat s : Table.seats) s.say(who == by ? by.name() + " no longer wants to go back." : who.name() + " would rather play on.");
        }
        count();
        tell();
    }

    /** Called regularly: someone may have left or taken too long. */
    synchronized void check() {
        if (asked == null) return;
        if (Table.over || !by.votes() || !moments.contains(asked)) asked = null;
        else if (System.currentTimeMillis() > until) {
            asked = null;
            for (Seat s : Table.seats) s.say("Not everyone answered, so the game goes on.");
        } else {
            count();
            if (asked != null) return;
        }
        tell();
    }

    private void count() {
        if (asked == null) return;
        for (Seat s : Table.seats) if (s.votes() && !yes.contains(s)) return;
        agreed = asked;
        asked = null;
    }

    synchronized boolean due() { return agreed != null; }

    private static void tell() { for (Seat s : Table.seats) s.later(); }

    /** The moments to choose from, and the request that is open. */
    synchronized String json() {
        StringJoiner list = new StringJoiner(",", "[", "]");
        for (Moment m : moments) list.add("[" + m.id + "," + Look.q(m.label) + "," + m.turn + "]");
        String open = "";
        if (asked != null || agreed != null) {
            StringJoiner still = new StringJoiner(",", "[", "]");
            if (asked != null) for (Seat s : Table.seats) if (s.votes() && !yes.contains(s)) still.add(Integer.toString(s.who()));
            open = ",\"vote\":{\"by\":" + by.who() + ",\"to\":" + Look.q((asked == null ? agreed : asked).label) + ",\"waiting\":" + still + ",\"left\":" + Math.max(0, until - System.currentTimeMillis()) / 1000 + "}";
        }
        return ",\"moments\":" + list + open;
    }
}
