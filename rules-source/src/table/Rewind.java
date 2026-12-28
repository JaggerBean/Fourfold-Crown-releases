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
    private boolean reminded;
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
        PhaseHandler now = game.getPhaseHandler();
        Player acting = now.getPriorityPlayer(), active = now.getPlayerTurn();
        if (now.getTurn() < 1 || acting == null || active == null) return;
        if (agreed != null) {
            check();
            if (agreed != null) back(game);
            return;
        }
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
        boolean voting = asked != null || agreed != null;
        moments.clear();
        by = null;
        yes.clear();
        latest = asked = agreed = null;
        recorder = new GameMemento.Recorder();
        stirred = true;
        if (voting) tell();
    }

    private void back(Game game) {
        Moment m = agreed;
        agreed = null;
        // Restoring can discard the recorder's history. Protect the current position independently.
        UndoManager undo = game.getUndoManager();
        UndoManager.Mark before;
        try {
            before = undo.markForRollback(game);
        } catch (RuntimeException e) {
            e.printStackTrace();
            before = null;
        }
        if (before == null || !before.memento().problems.isEmpty() || !m.memento.problems.isEmpty()) {
            failed(true);
            return;
        }
        PhaseHandler now = game.getPhaseHandler();
        int originalTurn = now.getTurn();
        var originalPhase = now.getPhase();
        Player priority = now.getPriorityPlayer(), active = now.getPlayerTurn();
        boolean safe;
        try {
            // Forge truncates the log even on failure. Keep it intact until success.
            if (undo.rollbackTo(game, new UndoManager.Mark(m.memento, before.logSize()))
                    && now.getTurn() == m.turn && now.getPriorityPlayer() != null && now.getPlayerTurn() != null) {
                game.getGameLog().truncateTo(m.log);
                restored(game, m);
                return;
            }
            safe = undo.rollbackTo(game, before) && now.getTurn() == originalTurn && now.getPhase() == originalPhase
                && now.getPriorityPlayer() == priority && now.getPlayerTurn() == active && game.getGameLog().size() == before.logSize();
        } catch (Throwable e) {
            // Table's event listener would otherwise swallow this and resume play.
            e.printStackTrace();
            safe = false;
        }
        failed(safe);
    }

    private void failed(boolean safe) {
        String message = safe ? "Rewind failed. Play continues from the current position."
            : "Rewind failed and the board could not be restored safely. The match has stopped. Please start a new match.";
        try {
            forget();
            for (Seat s : Table.seats) s.say(message);
            if (safe) {
                Table.story.note(message);
                tell();
            }
        } finally {
            // One process hosts one match. An unsafe board must never produce a result.
            if (!safe) System.exit(1);
        }
    }

    private void restored(Game game, Moment m) {
        while (!moments.isEmpty() && moments.peekFirst().id > m.id) moments.removeFirst();
        latest = m;
        turn = game.getPhaseHandler().getTurn();
        place = List.of(turn, String.valueOf(game.getPhaseHandler().getPhase()), game.getPhaseHandler().getPriorityPlayer().getId());
        stirred = false;
        Table.combos.clearResponse();
        for (Seat s : Table.seats) s.settled();
        Table.story.turn(m.page, m.label.endsWith("turn begins") ? "The table goes back to when " + m.label : "The table goes back to before " + m.label);
        // This moment is ahead of us again, so it waits for its next label.
        if (!m.label.endsWith("turn begins")) {
            moments.remove(m);
            m.label = null;
        }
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
        check();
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
        if (asked == null && agreed == null) return;
        long now = System.currentTimeMillis();
        if (Table.over || !by.votes() || !moments.contains(asked == null ? agreed : asked)
                || agreed != null && !unanimous()) {
            asked = agreed = null;
        } else if (now >= until) {
            String reason = asked == null ? "The rewind timed out waiting for a decision. Play continues."
                : "Not everyone answered, so the game goes on.";
            asked = agreed = null;
            for (Seat s : Table.seats) s.say(reason);
        } else if (agreed != null) {
            if (!reminded && now >= until - ANSWER_MS + 1000) {
                for (Seat s : Table.seats) if (s.asking()) {
                    s.say("Finish your current decision so the table can go back.");
                    reminded = true;
                }
            }
            return;
        } else {
            count();
            if (asked != null) return;
        }
        tell();
    }

    private void count() {
        if (asked == null || !unanimous()) return;
        agreed = asked;
        asked = null;
        reminded = false;
        until = System.currentTimeMillis() + ANSWER_MS;
    }

    private boolean unanimous() {
        for (Seat s : Table.seats) if (waiting(s)) return false;
        return true;
    }

    // A dropped connection still reserves a human seat. Only an actual handoff removes its vote.
    private boolean waiting(Seat s) { return s.needsVote() && !yes.contains(s); }

    synchronized boolean due() { return agreed != null; }

    private static void tell() { for (Seat s : Table.seats) s.later(); }

    /** The moments to choose from, and the request that is open. */
    synchronized String json() {
        StringJoiner list = new StringJoiner(",", "[", "]");
        for (Moment m : moments) list.add("[" + m.id + "," + Look.q(m.label) + "," + m.turn + "]");
        String open = "";
        if (asked != null || agreed != null) {
            StringJoiner still = new StringJoiner(",", "[", "]");
            if (asked != null) for (Seat s : Table.seats) if (waiting(s)) still.add(Integer.toString(s.who()));
            open = ",\"vote\":{\"by\":" + by.who() + ",\"to\":" + Look.q((asked == null ? agreed : asked).label) + ",\"waiting\":" + still + ",\"left\":" + Math.max(0, until - System.currentTimeMillis()) / 1000 + "}";
        }
        return ",\"moments\":" + list + open;
    }
}
