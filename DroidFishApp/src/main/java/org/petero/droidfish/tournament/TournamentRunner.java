package org.petero.droidfish.tournament;

import android.util.Pair;
import android.util.Log;
import org.petero.droidfish.EngineOptions;
import org.petero.droidfish.PGNOptions;
import org.petero.droidfish.book.BookOptions;
import org.petero.droidfish.book.TournamentBinBook;
import org.petero.droidfish.gamelogic.TextIO;
import org.petero.droidfish.engine.DroidComputerPlayer;
import org.petero.droidfish.engine.UCIOptions;
import org.petero.droidfish.gamelogic.Chess960Position;
import org.petero.droidfish.gamelogic.TournamentPositionGenerator;
import org.petero.droidfish.gamelogic.Game;
import org.petero.droidfish.gamelogic.GameTree;
import org.petero.droidfish.gamelogic.Move;
import org.petero.droidfish.gamelogic.PgnToken;
import org.petero.droidfish.gamelogic.Position;
import org.petero.droidfish.gamelogic.SearchListener;
import org.petero.droidfish.gamelogic.TimeControlData;

import java.io.IOException;
import org.json.JSONException;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Runs a saved tournament with two independent UCI engine processes.
 * Calls to Listener are made from the engine callback thread; marshal UI updates to the main thread.
 */
public final class TournamentRunner {
    public interface Listener {
        void onGameStarted(TournamentManager.Pairing pairing, String whiteName, String blackName);
        /** A previously active game was reconstructed from its durable checkpoint. */
        default void onGameRecovered(TournamentManager.Pairing pairing, int restoredPlies) { }
        /** Current tournament position, copied so the UI can safely render it. */
        void onPositionChanged(Position position, boolean whiteToMove, long whiteTimeMs, long blackTimeMs,
                               String whiteName, String blackName, String pgnMoves);
        /** Current position plus the actual move that led to it, for last-move highlighting. */
        default void onPositionChanged(Position position, boolean whiteToMove, long whiteTimeMs, long blackTimeMs,
                                       String whiteName, String blackName, String pgnMoves, Move lastMove) {
            onPositionChanged(position, whiteToMove, whiteTimeMs, blackTimeMs, whiteName, blackName, pgnMoves);
        }
        /** Persistent per-engine analysis text; each side retains its last line after moving. */
        void onEngineAnalysis(boolean white, String analysis);
        /** Consecutive moves from the current tournament main PV, used as plied arrows. */
        default void onEngineVariationHints(boolean white, long positionHash, ArrayList<Move> hints) { }
        void onReviewPosition(Position position, int ply, int totalPlies, String whiteAnalysis, String blackAnalysis, long moveTimeMs);
        void onMoveTime(boolean whiteMoved, long moveTimeMs, String openingName);
        /** Show the decided result immediately while the durable tournament commit is pending. */
        default void onGameResultPending(TournamentManager.Pairing pairing, TournamentManager.Outcome outcome, String reason) { }
        void onGameFinished(TournamentManager.Pairing pairing, TournamentManager.Outcome outcome, String pgn);
        /** Result plus the concrete rule/termination reason for the result announcement. */
        default void onGameFinished(TournamentManager.Pairing pairing, TournamentManager.Outcome outcome,
                                    String pgn, String reason) {
            onGameFinished(pairing, outcome, pgn);
        }
        void onTournamentFinished();
        void onError(String message, Throwable error);
    }

    /** Copy of the runner's existing search snapshots, indexed by position after opening. */
    public static final class AnalysisHistorySnapshot {
        public final ArrayList<String> white;
        public final ArrayList<String> black;
        public final int openingPlies;
        public final int completedPlies;
        AnalysisHistorySnapshot(ArrayList<String> white, ArrayList<String> black,
                                int openingPlies, int completedPlies) {
            this.white = white;
            this.black = black;
            this.openingPlies = openingPlies;
            this.completedPlies = completedPlies;
        }
    }

    private final TournamentManager tournament;
    private final Listener listener;
    private final EngineOptions engineOptions;
    private final BookOptions bookOptions;
    private final PGNOptions pgnOptions;
    private final long baseTimeMs, incrementMs;
    private final String openingPgn;
    private final int openingPlies;
    private final int openingStartIndex;
    private final boolean repeatOpening;
    private final double autoWinThreshold;
    private final boolean fastWinEnabled;
    /** Number of consecutive plies from the single tournament main PV to display as arrows. */
    private volatile int tournamentArrowCount = 1;
    private volatile double latestWhiteEvalPawns = Double.NaN;
    private volatile double latestBlackEvalPawns = Double.NaN;
    private final DroidComputerPlayer whitePlayer, blackPlayer;
    private final EngineListener whiteAnalysisListener, blackAnalysisListener;
    private Game game;
    private volatile CetClock clock;
    private TournamentManager.Pairing pairing;
    private TournamentManager.Engine whiteEngine, blackEngine;
    // UCI option snapshots are read from engine monitor callbacks while those callbacks
    // still hold the DroidComputerPlayer monitor. A concurrent map avoids acquiring the
    // runner monitor in the reverse (Player -> Runner) lock order.
    private final ConcurrentMap<String, ConcurrentMap<String, String>> tournamentUciOptionValues =
            new ConcurrentHashMap<>();
    // Rule callbacks can originate inside DroidComputerPlayer.processEngineOutput(),
    // which owns the player monitor. Run lock-taking tournament adjudication only after
    // returning from that callback so the lock order stays Runner -> Player, never both.
    private final ExecutorService engineRuleExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "CET-Tournament-Rule-Checks");
        thread.setDaemon(true);
        return thread;
    });
    private int whiteSearchId, blackSearchId;
    private volatile int activeWhiteId, activeBlackId;
    private long turnGeneration;
    private volatile boolean stopped, finished, paused;
    /** A finished game is persisted on a worker while the live runner lock stays free. */
    private volatile boolean finalizingGame;
    private volatile boolean nextGamePending;
    private volatile long gameResultPendingNs;
    private volatile long gameResultCommittedNs;
    /** Prevent a Resume tap and the delayed auto-advance worker from starting the same pairing twice. */
    private boolean startingNextGame;
    private boolean retryStartAfterStartingGame;
    private final ArrayList<Position> positionHistory = new ArrayList<>();
    private final ArrayList<String> whiteAnalysisHistory = new ArrayList<>();
    private final ArrayList<String> blackAnalysisHistory = new ArrayList<>();
    private final ArrayList<Long> moveTimeHistory = new ArrayList<>();
    private final Object analysisHistoryLock = new Object();
    private int reviewPly = -1;
    /** Opening plies applied before the runner starts its first engine search. */
    private int openingPliesApplied;
    private String currentOpeningName = "Starting position";
    /** Stable pre-opening position and main-line SAN/comments for exact crash recovery. */
    private String recoveryStartFen = "";
    private String recoveryVariantName = "";
    private final ArrayList<String> recoveryMoves = new ArrayList<>();
    private final ArrayList<String> recoveryComments = new ArrayList<>();
    private final ArrayList<Long> recoveryMoveClockMs = new ArrayList<>();
    private boolean checkpointReadFailed;
    private boolean recoveryGameReadyForCheckpoint;
    private String latestWhiteAnalysis = "WHITE analysis waiting…";
    private String latestBlackAnalysis = "BLACK analysis waiting…";
    private long lastMoveTimeMs;
    private volatile long currentTurnStartedNs;
    private volatile long currentTurnQueueSubmittedNs;
    private volatile long currentTurnQueueReturnedNs;
    private boolean humanAdjudication;
    private boolean drawRulesEnabled = true;
    private int drawMoveLimit = 50;
    private int drawRepetitionLimit = 3;
    private int drawMaximumFullMoves = 160;
    private int ruleStartFullMove = 1;
    private double evalDrawScore = 0.12;
    private int evalDrawCondition = 6;
    private int evalDrawConsecutive = 0;
    private int evalDrawLastFullMove = -1;

    // Both engines have agreed, but the side currently on move must first make
    // one confirming move. The opponent's first fresh evaluation of the resulting
    // position then decides whether the threshold still holds.
    private String fastWinPendingResult;
    private boolean fastWinConfirmingMoverWhite;
    private boolean fastWinAwaitingPostMoveEval;
    private boolean fastWinPostMoveEvalEngineWhite;
    private long fastWinPostMovePositionHash;

    /** Configure tournament-only automatic draw adjudication before start(). */
    public synchronized void configureDrawRules(boolean enabled, int moveRule, int repetitionCount, int maximumFullMoves) {
        configureDrawRules(enabled, moveRule, repetitionCount, maximumFullMoves, 1);
    }
    public synchronized void configureEvaluationDrawRule(double scorePawns, int conditionFullMoves) {
        if (game != null || pairing != null) throw new IllegalStateException("Draw rules must be configured before starting the tournament");
        evalDrawScore = Double.isFinite(scorePawns) && scorePawns >= 0 ? Math.min(100.0, scorePawns) : 0.12;
        evalDrawCondition = Math.max(1, Math.min(10000, conditionFullMoves));
    }

    /** Change the number of consecutive main-PV plies displayed as tournament arrows. */
    public void setTournamentArrowCount(int count) {
        tournamentArrowCount = Math.max(1, Math.min(8, count));
    }

    public synchronized void configureDrawRules(boolean enabled, int moveRule, int repetitionCount, int maximumFullMoves, int startFullMove) {
        if (game != null || pairing != null) throw new IllegalStateException("Draw rules must be configured before starting the tournament");
        drawRulesEnabled = enabled;
        drawMoveLimit = Math.max(1, Math.min(10000, moveRule));
        drawRepetitionLimit = Math.max(2, Math.min(100, repetitionCount));
        drawMaximumFullMoves = Math.max(1, Math.min(10000, maximumFullMoves));
        ruleStartFullMove = Math.max(1, Math.min(10000, startFullMove));
    }

    private boolean applyConfiguredDrawRules() {
        if (!drawRulesEnabled || game == null) return false;
        Position pos = game.currPos();
        if (pos.fullMoveCounter < ruleStartFullMove) return false;
        if (pos.halfMoveClock >= drawMoveLimit * 2) {
            game.adjudicateTournament("1/2-1/2");
            finishCurrentGame(TournamentManager.Outcome.DRAW, "50-move rule");
            return true;
        }
        if (pos.fullMoveCounter > drawMaximumFullMoves) {
            game.adjudicateTournament("1/2-1/2");
            finishCurrentGame(TournamentManager.Outcome.DRAW, "maximum-move rule");
            return true;
        }
        long hash = pos.zobristHash(); int occurrences = 0;
        for (Position historic : positionHistory) if (historic.zobristHash() == hash) occurrences++;
        if (occurrences >= drawRepetitionLimit) {
            game.adjudicateTournament("1/2-1/2");
            finishCurrentGame(TournamentManager.Outcome.DRAW, "threefold repetition");
            return true;
        }
        return false;
    }

    public TournamentRunner(TournamentManager tournament, Listener listener,
                            EngineOptions engineOptions, BookOptions bookOptions,
                            long baseTimeMs, long incrementMs,
                            String openingPgn, int openingPlies) {
        this(tournament, listener, engineOptions, bookOptions, baseTimeMs, incrementMs, openingPgn, openingPlies, false);
    }

    public TournamentRunner(TournamentManager tournament, Listener listener,
                            EngineOptions engineOptions, BookOptions bookOptions,
                            long baseTimeMs, long incrementMs,
                            String openingPgn, int openingPlies, boolean repeatOpening) {
        this(tournament, listener, engineOptions, bookOptions, baseTimeMs, incrementMs, openingPgn, openingPlies, repeatOpening, tournament == null ? 1 : tournament.openingStartIndex());
    }

    public TournamentRunner(TournamentManager tournament, Listener listener,
                            EngineOptions engineOptions, BookOptions bookOptions,
                            long baseTimeMs, long incrementMs,
                            String openingPgn, int openingPlies, boolean repeatOpening, int openingStartIndex) {
        this(tournament, listener, engineOptions, bookOptions, baseTimeMs, incrementMs, openingPgn, openingPlies, repeatOpening, openingStartIndex, 10.0, false);
    }

    public TournamentRunner(TournamentManager tournament, Listener listener,
                            EngineOptions engineOptions, BookOptions bookOptions,
                            long baseTimeMs, long incrementMs,
                            String openingPgn, int openingPlies, boolean repeatOpening, int openingStartIndex,
                            double autoWinThreshold, boolean fastWinEnabled) {
        if (tournament == null || listener == null) throw new IllegalArgumentException("Tournament and listener are required");
        if (baseTimeMs < 1 || baseTimeMs > Integer.MAX_VALUE || incrementMs < 0 || incrementMs > Integer.MAX_VALUE)
            throw new IllegalArgumentException("Time values are outside supported UCI millisecond range");
        this.tournament = tournament;
        this.listener = listener;
        this.engineOptions = engineOptions == null ? new EngineOptions() : engineOptions;
        this.bookOptions = bookOptions == null ? new BookOptions() : bookOptions;
        this.baseTimeMs = baseTimeMs;
        this.incrementMs = incrementMs;
        this.openingPgn = openingPgn == null ? "" : openingPgn;
        this.openingPlies = Math.max(0, openingPlies);
        this.repeatOpening = repeatOpening;
        this.openingStartIndex = Math.max(1, openingStartIndex);
        this.autoWinThreshold = autoWinThreshold > 0.0 && !Double.isInfinite(autoWinThreshold) && !Double.isNaN(autoWinThreshold) ? autoWinThreshold : 10.0;
        this.fastWinEnabled = fastWinEnabled;
        pgnOptions = new PGNOptions();
        // Tournament move comments are part of the exported record, not optional UI comments.
        pgnOptions.exp.comments = true;
        // Preserve native GameTree clock data as standard PGN [%clk hh:mm:ss]
        // annotations. The PGN reader consumes [%clk] into Node.remainingTime,
        // so embedding it in ordinary comment text is not sufficient.
        pgnOptions.exp.clockInfo = true;
        pgnOptions.exp.blackMoveNrAfterComment = false;
        whiteAnalysisListener = new EngineListener(true);
        blackAnalysisListener = new EngineListener(false);
        whitePlayer = new DroidComputerPlayer(whiteAnalysisListener);
        blackPlayer = new DroidComputerPlayer(blackAnalysisListener);
        // Keep the final-info flush specific to tournament PGN capture; normal
        // DroidFish analysis/search sessions retain their existing update cadence.
        whitePlayer.setFlushAnalysisBeforeResult(true);
        blackPlayer.setFlushAnalysisBeforeResult(true);
        whitePlayer.setEngineOptions(this.engineOptions);
        blackPlayer.setEngineOptions(this.engineOptions);
        // A selected custom FEN, PGN/BIN opening, or generated non-standard start
        // is authoritative. Do not let DroidFish's own book replace it.
        BookOptions tournamentBookOptions = new BookOptions(this.bookOptions);
        boolean selectedCustomFen = !tournament.openingFen().trim().isEmpty();
        boolean selectedExternalOpening = !this.openingPgn.trim().isEmpty() || !tournament.openingBinPath().trim().isEmpty();
        if (selectedCustomFen || selectedExternalOpening || tournament.startPositionMode() != TournamentManager.StartPositionMode.STANDARD) {
            tournamentBookOptions.filename = "";
            tournamentBookOptions.maxLength = 0;
            tournamentBookOptions.preferMainLines = false;
        }
        whitePlayer.setBookOptions(tournamentBookOptions);
        blackPlayer.setBookOptions(tournamentBookOptions);
    }

    public void start() {
        TournamentDiagnostics.setTournamentState("running", "runner start requested");
        TournamentDiagnostics.setPhase("tournament_game_start", "opening game starter thread");
        synchronized (this) {
            if (stopped) throw new IllegalStateException("Runner has been stopped");
        }
        // Opening playback deliberately waits 500 ms per ply. Never run that loop on
        // the Android UI thread: queued board updates would otherwise all render at once.
        Thread starter = new Thread(() -> {
            synchronized (TournamentRunner.this) {
                if (stopped || finished || paused) return;
            }
            startNextGame();
        }, "Tournament-Game-Starter");
        starter.setDaemon(true);
        starter.start();
    }

    /** Pause without discarding the current game, position, or completed schedule. */
    public synchronized void pause() {
        if (stopped || finished || paused) return;
        paused = true;
        TournamentDiagnostics.setTournamentState("paused", "runner pause requested");
        turnGeneration++;
        if (clock != null) clock.pause();
        // Persist the stable board and settled clock values at an intentional pause.
        persistActiveGameCheckpoint();
        // Keep both UCI processes loaded. Stop only their current searches; pause/resume
        // should not pay the engine startup and NNUE-loading cost again.
        whitePlayer.stopSearch();
        blackPlayer.stopSearch();
    }

    /** Resume the same in-memory game position using the already-loaded UCI processes. */
    public void resume() {
        boolean startFreshGame;
        synchronized (this) {
            if (stopped || finished || !paused) return;
            paused = false;
            TournamentDiagnostics.setTournamentState("running", "runner resumed");
            // A result writer owns the completed PGN until it commits. It will
            // schedule the next game, unless a later pause/stop intervenes.
            if (finalizingGame) return;
            // The delayed-advance worker may already be in the process of creating
            // the next game. Let that one startup finish; retry only if it exits
            // without having produced a live game.
            if (startingNextGame) {
                retryStartAfterStartingGame = true;
                return;
            }
            startFreshGame = nextGamePending || game == null || pairing == null;
            if (startFreshGame) nextGamePending = false;
            if (!startFreshGame) {
                // The engines were deliberately not unloaded on pause. Re-queue their
                // configured engine IDs and continue from the exact same Game position.
                activeWhiteId = ++whiteSearchId;
                activeBlackId = ++blackSearchId;
                whitePlayer.queueStartEngine(activeWhiteId, whiteEngine.executableId);
                blackPlayer.queueStartEngine(activeBlackId, blackEngine.executableId);
                notifyPosition();
                requestMove(game.currPos().whiteMove);
            }
        }
        if (startFreshGame) {
            Thread starter = new Thread(this::startNextGame, "Tournament-Resume-Starter");
            starter.setDaemon(true);
            starter.start();
        }
    }

    /** Lock-free state read for UI callbacks; paused is volatile and needs no runner monitor. */
    public boolean isPaused() { return paused; }
    public boolean isFinished() { return finished; }

    /** Return the UCI options for the explicitly selected side, not the side to move. */
    public synchronized UCIOptions getUciOptionsForTournamentEngine(boolean whiteSide, String engineId) {
        TournamentManager.Engine engine = whiteSide ? whiteEngine : blackEngine;
        if (engineId == null || engine == null || !engineId.equals(engine.id)) return null;
        return (whiteSide ? whitePlayer : blackPlayer).getUCIOptions();
    }

    /** Apply edited values to the exact side and retain them across engine restarts. */
    public synchronized void setUciOptionsForTournamentEngine(boolean whiteSide, String engineId,
                                                                Map<String, String> options) {
        TournamentManager.Engine engine = whiteSide ? whiteEngine : blackEngine;
        if (engineId == null || engine == null || !engineId.equals(engine.id) || options == null) return;
        ConcurrentMap<String, String> saved = tournamentUciOptionValues.computeIfAbsent(
                engineId, ignored -> new ConcurrentHashMap<>());
        saved.putAll(options);
        (whiteSide ? whitePlayer : blackPlayer).setEngineUCIOptions(options);
    }
    public boolean isStopped() { return stopped; }

    /** Wait on a worker thread until a completed game and its PGN callback have persisted. */
    public void awaitPendingGameFinalization() throws InterruptedException {
        synchronized (this) {
            while (finalizingGame) wait();
        }
    }

    private boolean usesClock() {
        TournamentManager.TimeMode mode = tournament.timeMode();
        return mode == TournamentManager.TimeMode.CLOCK || mode == TournamentManager.TimeMode.MOVE_PERIOD;
    }

    public synchronized long remainingMs(boolean white) {
        CetClock c = clock;
        if (c == null || !usesClock()) return -1;
        return c.remainingMs(white);
    }
    public synchronized boolean whiteToMove() { return game != null && game.currPos().whiteMove; }
    public synchronized long activeMoveTimeMs() {
        if(game==null || pairing==null || paused || finished || stopped || currentTurnStartedNs==0) return -1;
        return Math.max(0,(System.nanoTime()-currentTurnStartedNs)/1_000_000L);
    }

    public synchronized void stop() {
        stopped = true;
        TournamentDiagnostics.setTournamentState("stopped", "runner stop requested");
        paused = false;
        nextGamePending = false;
        turnGeneration++;
        if (clock != null) clock.pause();
        persistActiveGameCheckpoint();
        whitePlayer.shutdownEngine();
        blackPlayer.shutdownEngine();
        engineRuleExecutor.shutdown();
    }

    /** Navigate completed plies while paused; -1 means return to live position. */
    public synchronized void reviewPreviousMove() {
        if (!paused || game == null || positionHistory.isEmpty()) return;
        if (reviewPly < 0) reviewPly = Math.max(0, positionHistory.size() - 2);
        else reviewPly = Math.max(0, reviewPly - 1);
        publishReviewPosition();
    }

    public synchronized void reviewNextMove() {
        if (!paused || game == null || positionHistory.isEmpty()) return;
        if (reviewPly < 0) return;
        if (reviewPly >= positionHistory.size() - 1) reviewPly = -1;
        else reviewPly++;
        publishReviewPosition();
    }

    public synchronized void adjudicate(String result) {
        if (stopped || finished || paused == false || game == null || pairing == null) return;
        if (!("1-0".equals(result) || "0-1".equals(result) || "1/2-1/2".equals(result))) return;
        turnGeneration++;
        clock.pause();
        // finishCurrentGame() requests both engine stops after announcing the outcome.
        humanAdjudication = true;
        game.adjudicateTournament(result);
        TournamentManager.Outcome outcome = "1-0".equals(result) ? TournamentManager.Outcome.WHITE_WIN :
                "0-1".equals(result) ? TournamentManager.Outcome.BLACK_WIN : TournamentManager.Outcome.DRAW;
        finishCurrentGame(outcome, "manual adjudication");
    }

    private void publishReviewPosition() {
        int index = reviewPly < 0 ? positionHistory.size() - 1 : reviewPly;
        if (index < 0 || index >= positionHistory.size()) return;
        listener.onReviewPosition(new Position(positionHistory.get(index)), index, positionHistory.size() - 1,
                whiteAnalysisHistory.get(index), blackAnalysisHistory.get(index), moveTimeHistory.get(index));
    }

    private synchronized void recordPosition(long moveTimeMs) {
        synchronized (analysisHistoryLock) {
            Position position = new Position(game.currPos());
            positionHistory.add(position);
            // The engine whose turn it is must publish fresh search information
            // for this position. Do not copy its previous position's analysis into
            // the new graph row; retain the opponent's last completed output.
            whiteAnalysisHistory.add(position.whiteMove ? "WHITE analysis waiting…" : latestWhiteAnalysis);
            blackAnalysisHistory.add(position.whiteMove ? latestBlackAnalysis : "BLACK analysis waiting…");
            moveTimeHistory.add(Math.max(0, moveTimeMs));
            reviewPly = -1;
        }
    }

    /**
     * Return the existing per-position analysis cache for the graph. Index 0 is
     * the first position after the assigned opening; each subsequent index is
     * the position after one completed engine move. No engine search is started.
     */
    public AnalysisHistorySnapshot getAnalysisHistorySnapshot() {
        synchronized (analysisHistoryLock) {
            return new AnalysisHistorySnapshot(new ArrayList<>(whiteAnalysisHistory),
                    new ArrayList<>(blackAnalysisHistory), openingPliesApplied,
                    openingPliesApplied + Math.max(0, positionHistory.size() - 1));
        }
    }

    /** Select a BIN line on a throwaway position so it can be persisted before replaying it. */
    private ArrayList<String> selectBinOpeningLine(String path) {
        ArrayList<String> selected = new ArrayList<>();
        Game probe = new Game(new EmptyPgnReceiver(), new TimeControlData());
        TournamentBinBook binBook = new TournamentBinBook(path);
        int limit = openingPlies <= 0 ? 256 : openingPlies;
        for (int ply = 0; ply < limit; ply++) {
            Move move = binBook.choose(probe);
            if (move == null) break;
            String san = TextIO.moveToString(probe.currPos(), move, false, false);
            Pair<Boolean, Move> result = probe.processString(san);
            if (result == null || !Boolean.TRUE.equals(result.first) || result.second == null) break;
            selected.add(san);
            if (probe.getGameState() != Game.GameState.ALIVE) break;
        }
        return selected;
    }

    /** Apply the exact stored SAN line for this pairing and publish each opening ply. */
    private int applyAssignedOpening(String sanLine) {
        if (sanLine == null || sanLine.trim().isEmpty()) return 0;
        int applied = 0;
        int delayMs = currentOpeningName.toLowerCase(java.util.Locale.US).contains("polyglot") ? 250 : 500;
        for (String san : sanLine.trim().split("\\s+")) {
            int openingPly = applied + 1;
            String fenBefore = TextIO.toFEN(game.currPos());
            String context = "game=" + pairing.index + " round=" + pairing.round +
                    " opening=" + currentOpeningName + " ply=" + openingPly +
                    " san=" + san + " fenBefore=" + fenBefore;
            // Durable context is intentionally limited to opening replay (not every
            // engine search callback), so the next startup can identify the exact
            // SAN/FEN being applied without adding work to engine NPS.
            TournamentDiagnostics.setFailureContext("opening_ply_apply", context);
            Pair<Boolean, Move> result;
            try {
                result = game.processString(san);
            } catch (RuntimeException error) {
                TournamentDiagnostics.recordError("OPENING", "opening_san_apply_failed " + context, error);
                throw error;
            }
            if (result == null || !Boolean.TRUE.equals(result.first) || result.second == null) {
                TournamentDiagnostics.record("OPENING", "opening_san_rejected",
                        context + " parserReturned=" + (result == null ? "null" : String.valueOf(result.first)));
                TournamentDiagnostics.setFailureContext("opening_line_rejected", context);
                break;
            }
            applied++;
            addCurrentMoveComment("Book.");
            recoveryMoves.add(san);
            recoveryComments.add("Book.");
            recoveryMoveClockMs.add(lastMoveRemainingTimeMs());
            long whiteMs = clock == null || !usesClock() ? 0L : clock.remainingMs(true);
            long blackMs = clock == null || !usesClock() ? 0L : clock.remainingMs(false);
            TournamentDiagnostics.setFailureContext("opening_position_callback", context +
                    " fenAfter=" + TextIO.toFEN(game.currPos()) + " callback=dispatching");
            try {
                listener.onPositionChanged(new Position(game.currPos()), game.currPos().whiteMove, whiteMs, blackMs,
                        whiteEngine.displayName, blackEngine.displayName, currentPgnMoves(), game.getLastMove());
            } catch (RuntimeException error) {
                TournamentDiagnostics.recordError("OPENING", "opening_position_callback_failed " + context, error);
                throw error;
            }
            try { Thread.sleep(delayMs); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            if (game.getGameState() != Game.GameState.ALIVE) break;
        }
        TournamentDiagnostics.setFailureContext("opening_playback_finished",
                "game=" + pairing.index + " appliedPlies=" + applied + " fen=" + TextIO.toFEN(game.currPos()));
        return applied;
    }

    private void startNextGame() {
        synchronized (this) {
            if (stopped || finished || paused || finalizingGame || startingNextGame) return;
            startingNextGame = true;
        }
        boolean retry = false;
        try {
            startNextGameInternal();
        } catch (RuntimeException startError) {
            TournamentDiagnostics.recordError("GAME_START", "uncaught_game_start_failure", startError);
            stop();
            listener.onError("Could not prepare or start the next tournament game", startError);
        } finally {
            synchronized (this) {
                startingNextGame = false;
                if (retryStartAfterStartingGame) {
                    retryStartAfterStartingGame = false;
                    retry = !stopped && !finished && !paused && !finalizingGame &&
                            (game == null || pairing == null || game.getGameState() != Game.GameState.ALIVE);
                }
                notifyAll();
            }
            if (retry) startNextGame();
        }
    }

    private void startNextGameInternal() {
        if (stopped || finished || paused || finalizingGame) return;
        final long gameLoadStartedNs = System.nanoTime();
        long sinceResultCommitMs = gameResultCommittedNs == 0L ? -1L :
                Math.max(0L, (gameLoadStartedNs - gameResultCommittedNs) / 1_000_000L);
        TournamentDiagnostics.record("GAME_START", "next_game_setup_started",
                "sinceResultCommitMs=" + sinceResultCommitMs);
        TournamentDiagnostics.setPhase("load_current_game", "resolve next pairing");
        pairing = tournament.current();
        latestWhiteEvalPawns = Double.NaN;
        latestBlackEvalPawns = Double.NaN;
        clearFastWinPending();
        evalDrawConsecutive = 0; evalDrawLastFullMove = -1;
        if (pairing == null) {
            finished = true;
            TournamentDiagnostics.setTournamentState("completed", "all tournament pairings finished");
            TournamentDiagnostics.setPhase("tournament_completed", "all pairings finished");
            whitePlayer.shutdownEngine();
            blackPlayer.shutdownEngine();
            listener.onTournamentFinished();
            return;
        }
        recoveryGameReadyForCheckpoint = false;
        recoveryStartFen = "";
        recoveryMoves.clear();
        recoveryComments.clear();
        recoveryMoveClockMs.clear();
        long activePairingStartedNs = System.nanoTime();
        try {
            tournament.setActivePairing(pairing.index);
            TournamentDiagnostics.record("GAME_START", "active_pairing_state_ready", "game=" + pairing.index +
                    " elapsedMs=" + ((System.nanoTime() - activePairingStartedNs) / 1_000_000L));
        } catch (IOException | JSONException activeSaveError) {
            listener.onError("Could not save active scheduled game", activeSaveError);
            stop();
            return;
        }
        whiteEngine = findEngine(pairing.whiteEngineId);
        blackEngine = findEngine(pairing.blackEngineId);
        TournamentDiagnostics.record("GAME", "pairing_loaded", "index=" + pairing.index + " round=" + pairing.round +
                " white=" + whiteEngine.displayName + " black=" + blackEngine.displayName);
        TimeControlData tc = new TimeControlData();
        if (tournament.timeMode() == TournamentManager.TimeMode.MOVE_PERIOD)
            tc.setTimeControl((int)baseTimeMs, tournament.limitValue(), (int)baseTimeMs);
        else
            tc.setTimeControl((int)baseTimeMs, 0, (int)incrementMs);
        game = new Game(new EmptyPgnReceiver(), tc);
        recoveryVariantName = "";
        String customFen = tournament.openingFen().trim().replaceAll("\\s+", " ");
        boolean customFenActive = !customFen.isEmpty();
        boolean externalOpeningActive = !openingPgn.trim().isEmpty() || !tournament.openingBinPath().trim().isEmpty();
        boolean generatedVariantActive = !customFenActive && !externalOpeningActive &&
                tournament.startPositionMode() != TournamentManager.StartPositionMode.STANDARD;
        TournamentPositionGenerator.PositionPair generatedPair = null;
        currentOpeningName = "Starting position";
        long positionPreparationStartedNs = System.nanoTime();
        TournamentDiagnostics.setPhase("fen_and_move_history_preparation", "game=" + pairing.index);
        try {
            if (customFenActive) {
                Position customPosition = TextIO.readFEN(customFen);
                game.setPos(customPosition);
                recoveryVariantName = customPosition.isChess960() ? "Chess960 (Custom FEN)" : "Custom FEN";
                game.tree.setTournamentVariant(recoveryVariantName);
                currentOpeningName = "Custom FEN";
            } else if (generatedVariantActive) {
                switch (tournament.startPositionMode()) {
                    case CHESS960: {
                        int id = ((tournament.chess960StartId() - 1 + pairing.index) % 960) + 1;
                        game.setPos(TextIO.readFEN(Chess960Position.fenForId(id)));
                        recoveryVariantName = "Chess960";
                        game.tree.setTournamentVariant(recoveryVariantName);
                        currentOpeningName = "Chess960 #" + id;
                        break;
                    }
                    case DFRC: {
                        generatedPair = TournamentPositionGenerator.dfrc(tournament.startingPositionSeed(),
                                tournament.positionPairSequenceIndex(pairing));
                        game.setPos(TextIO.readFEN(generatedPair.fen));
                        // Keep Chess960 in the tag so saved/reloaded games restore the
                        // special castling state, while retaining the DFRC identity.
                        recoveryVariantName = "Chess960 (Double Fischer Random Chess)";
                        game.tree.setTournamentVariant(recoveryVariantName);
                        currentOpeningName = "DFRC W#" + generatedPair.whiteId + " / B#" + generatedPair.blackId;
                        break;
                    }
                    case CHESS324: {
                        generatedPair = TournamentPositionGenerator.chess324(tournament.startingPositionSeed(),
                                tournament.positionPairSequenceIndex(pairing));
                        game.setPos(TextIO.readFEN(generatedPair.fen));
                        recoveryVariantName = "Chess324 (Kaufman)";
                        game.tree.setTournamentVariant(recoveryVariantName);
                        currentOpeningName = "Chess324 W#" + generatedPair.whiteId + " / B#" + generatedPair.blackId;
                        break;
                    }
                    case STANDARD:
                    default:
                        break;
                }
            }
        } catch (Exception invalidStartPosition) {
            listener.onError("Could not create the configured tournament starting position", invalidStartPosition);
            stop(); return;
        }
        recoveryStartFen = TextIO.toFEN(game.currPos());
        recoveryMoves.clear();
        recoveryComments.clear();
        recoveryMoveClockMs.clear();
        TournamentDiagnostics.record("GAME", "starting_position_prepared", "game=" + pairing.index +
                " elapsedMs=" + ((System.nanoTime() - positionPreparationStartedNs) / 1_000_000L) +
                " fen=" + recoveryStartFen);
        game.tree.setPlayerNames(whiteEngine.displayName, blackEngine.displayName);
        synchronized (analysisHistoryLock) {
            positionHistory.clear(); whiteAnalysisHistory.clear(); blackAnalysisHistory.clear(); moveTimeHistory.clear();
            openingPliesApplied = 0;
        }
        reviewPly = -1; lastMoveTimeMs = 0; humanAdjudication = false;
        latestWhiteAnalysis = "WHITE analysis waiting…"; latestBlackAnalysis = "BLACK analysis waiting…";
        String eventType = tournament.format().name().toLowerCase(java.util.Locale.US).replace('_', ' ');
        String pgnTimeControl = tournament.timeMode() == TournamentManager.TimeMode.MOVE_PERIOD
                ? tournament.limitValue() + "/" + (baseTimeMs / 1000)
                : (baseTimeMs / 1000) + "+" + String.format(java.util.Locale.US, "%g", incrementMs / 1000.0);
        game.tree.setTournamentMetadata(tournament.pgnEventName(pairing), "DroidFish", pgnRoundNumber(pairing) + "." + gameNumberInRound(pairing),
                eventType, pgnTimeControl);
        try {
            game.tree.setTournamentDate(tournament.ensurePairingPgnDate(pairing.index));
        } catch (IOException | JSONException dateError) {
            listener.onError("Could not save scheduled game date", dateError);
            stop();
            return;
        }
        clock = tournament.timeMode() == TournamentManager.TimeMode.MOVE_PERIOD
                ? new CetClock(baseTimeMs, baseTimeMs, tournament.limitValue())
                : new CetClock(baseTimeMs, incrementMs);

        // Every pairing owns a persisted opening assignment. PGN assignments are
        // prepared with the tournament; BIN lines are drawn once on first use and
        // persisted before engines begin. Replay therefore cannot consume a new
        // opening number or make a different random Polyglot selection.
        long openingPreparationStartedNs = System.nanoTime();
        TournamentDiagnostics.setPhase("opening_assignment_and_application", "game=" + pairing.index);
        try {
            if (!customFenActive && !generatedVariantActive && !pairing.openingAssigned) {
                if (!tournament.openingBinPath().trim().isEmpty()) {
                    ArrayList<String> selectedLine = selectBinOpeningLine(tournament.openingBinPath());
                    tournament.setPairingOpeningIfMissing(pairing.index, selectedLine, "Polyglot BIN opening");
                } else {
                    tournament.prepareOpeningAssignments();
                }
            }
        } catch (IOException | JSONException openingSaveError) {
            listener.onError("Could not save scheduled opening assignment", openingSaveError);
            stop();
            return;
        }
        pairing = tournament.pairings().get(pairing.index);
        if (!customFenActive && !generatedVariantActive) {
            currentOpeningName = pairing.openingName == null || pairing.openingName.trim().isEmpty()
                    ? "Starting position" : pairing.openingName;
        }
        TournamentDiagnostics.record("OPENING", "assignment_prepared", "game=" + pairing.index +
                " name=" + currentOpeningName + " elapsedMs=" +
                ((System.nanoTime() - openingPreparationStartedNs) / 1_000_000L));
        game.tree.setTournamentOpening(currentOpeningName);
        // Publish the new game before the opening callbacks. The Mirror Board
        // clears its previous game's move history in onGameStarted.
        listener.onGameStarted(pairing, whiteEngine.displayName, blackEngine.displayName);
        long openingPlaybackStartedNs = System.nanoTime();
        boolean recovered = restoreActiveGameCheckpoint();
        if (stopped) return;
        int appliedPlies;
        if (recovered) {
            appliedPlies = openingPliesApplied;
            TournamentDiagnostics.record("RECOVERY", "active_game_position_restored", "game=" + pairing.index +
                    " plies=" + recoveryMoves.size() + " openingPlies=" + appliedPlies +
                    " fen=" + TextIO.toFEN(game.currPos()));
            listener.onPositionChanged(new Position(game.currPos()), game.currPos().whiteMove,
                    usesClock() ? clock.remainingMs(true) : 0L, usesClock() ? clock.remainingMs(false) : 0L,
                    whiteEngine.displayName, blackEngine.displayName, currentPgnMoves(), game.getLastMove());
            listener.onGameRecovered(pairing, recoveryMoves.size());
        } else {
            appliedPlies = (customFenActive || generatedVariantActive) ? 0 : applyAssignedOpening(pairing.openingSanLine);
            synchronized (analysisHistoryLock) { openingPliesApplied = appliedPlies; }
        }
        if (stopped) return;
        recoveryGameReadyForCheckpoint = true;
        TournamentDiagnostics.record("OPENING", recovered ? "opening_restored_from_checkpoint" : "opening_applied",
                "game=" + pairing.index + " plies=" + appliedPlies +
                " elapsedMs=" + ((System.nanoTime() - openingPlaybackStartedNs) / 1_000_000L));
        TournamentDiagnostics.setFailureContext("opening_complete",
                "game=" + pairing.index + " plies=" + appliedPlies + " fen=" + TextIO.toFEN(game.currPos()));
        if (!customFenActive && !generatedVariantActive && appliedPlies == 0 && pairing.openingSanLine != null && !pairing.openingSanLine.trim().isEmpty()) {
            listener.onError("The saved opening assignment for Game " + (pairing.index + 1) +
                    " contains no legal moves from the starting position.", null);
            stop();
            return;
        }
        if (game.getGameState() != Game.GameState.ALIVE) {
            finishCurrentGame(resultForState(game.getGameState()));
            return;
        }
        if (!recovered && tournament.timeMode() == TournamentManager.TimeMode.MOVE_PERIOD) {
            // Opening PGN/BIN plies are already present on the board before the engines
            // start. Count those completed moves toward each side's first time control.
            Position openingPosition = game.currPos();
            int completedBlackMoves = Math.max(0, openingPosition.fullMoveCounter - 1);
            int completedWhiteMoves = completedBlackMoves + (openingPosition.whiteMove ? 0 : 1);
            clock.setMovesPlayed(completedWhiteMoves, completedBlackMoves);
        }
        if (!recovered) recordPosition(0);
        persistActiveGameCheckpoint();
        TournamentDiagnostics.record("GAME", "position_history_initialized", "game=" + pairing.index +
                " positions=" + positionHistory.size() + " elapsedSinceLoadMs=" +
                ((System.nanoTime() - gameLoadStartedNs) / 1_000_000L));
        listener.onMoveTime(false, 0, currentOpeningName);
        whitePlayer.setEngineOptions(engineOptions);
        blackPlayer.setEngineOptions(engineOptions);
        whitePlayer.uciNewGame();
        blackPlayer.uciNewGame();
        activeWhiteId = ++whiteSearchId;
        activeBlackId = ++blackSearchId;
        String whiteDiagnosticContext = "game=" + pairing.index + " round=" + pairing.round + " side=White engine=" + whiteEngine.displayName + " executable=" + whiteEngine.executableId;
        String blackDiagnosticContext = "game=" + pairing.index + " round=" + pairing.round + " side=Black engine=" + blackEngine.displayName + " executable=" + blackEngine.executableId;
        boolean whiteAlreadyLoaded = whitePlayer.computerLoaded();
        boolean blackAlreadyLoaded = blackPlayer.computerLoaded();
        whiteAnalysisListener.prepareEngineStart(whiteDiagnosticContext, whiteAlreadyLoaded);
        blackAnalysisListener.prepareEngineStart(blackDiagnosticContext, blackAlreadyLoaded);
        TournamentDiagnostics.setPhase("engine_process_start", whiteDiagnosticContext + " | " + blackDiagnosticContext);
        TournamentDiagnostics.setFailureContext("engine_process_start",
                whiteDiagnosticContext + " | " + blackDiagnosticContext + " fen=" + TextIO.toFEN(game.currPos()));
        whitePlayer.queueStartEngine(activeWhiteId, whiteEngine.executableId, whiteDiagnosticContext);
        blackPlayer.queueStartEngine(activeBlackId, blackEngine.executableId, blackDiagnosticContext);
        if (!whiteAlreadyLoaded) startEngineReadyWatchdog(true, whiteDiagnosticContext);
        if (!blackAlreadyLoaded) startEngineReadyWatchdog(false, blackDiagnosticContext);
        notifyPosition();
        TournamentDiagnostics.record("GAME", "engine_start_requests_dispatched", "game=" + pairing.index +
                " setupElapsedMs=" + ((System.nanoTime() - gameLoadStartedNs) / 1_000_000L));
        requestMove(game.currPos().whiteMove);
    }

    private void startEngineReadyWatchdog(final boolean white, final String context) {
        final EngineListener target = white ? whiteAnalysisListener : blackAnalysisListener;
        Thread watchdog = new Thread(() -> {
            try { Thread.sleep(60000L); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
            if (!target.isReadySeen() && !stopped && !finished && !paused)
                TournamentDiagnostics.record("TIMEOUT", "uci_startup_timeout", context +
                        " no readyok was observed within 60000ms; phase=" + TournamentDiagnostics.currentPhase());
        }, "Tournament-UCI-Ready-Watchdog-" + (white ? "White" : "Black"));
        watchdog.setDaemon(true);
        watchdog.start();
    }

    /**
     * PGN metadata preserves the existing round-robin cycle convention.
     * Swiss uses the manager's explicit round and per-round game number.
     */
    private int gamesPerPgnRound() {
        if (tournament.format() == TournamentManager.Format.ROUND_ROBIN) {
            int n = tournament.engines().size();
            return Math.max(1, (n * (n - 1) / 2) * tournament.gamesPerPair());
        }
        return Math.max(1, tournament.pairings().size());
    }

    private int pgnRoundNumber(TournamentManager.Pairing target) {
        if (tournament.format() == TournamentManager.Format.SWISS || tournament.format() == TournamentManager.Format.CUP) return Math.max(1, target.round);
        return Math.max(1, target.index / gamesPerPgnRound() + 1);
    }

    /** Sequential game number inside the complete tournament round. */
    private String gameNumberInRound(TournamentManager.Pairing target) {
        if (tournament.format() == TournamentManager.Format.SWISS || tournament.format() == TournamentManager.Format.CUP) return Integer.toString(target.gameNumber);
        return Integer.toString(target.index % gamesPerPgnRound() + 1);
    }

    private TournamentManager.Engine findEngine(String id) {
        for (TournamentManager.Engine engine : tournament.engines()) if (engine.id.equals(id)) return engine;
        throw new IllegalStateException("Tournament references unknown engine: " + id);
    }

    private synchronized void requestMove(boolean whiteToMove) {
        if (stopped || finished || paused || finalizingGame || game == null || game.getGameState() != Game.GameState.ALIVE) return;
        if (usesClock() && clock.isExpired()) {
            game.markTimeout(whiteToMove);
            finishCurrentGame(resultForState(game.getGameState()));
            return;
        }
        Pair<Position, ArrayList<Move>> history = game.getUCIHistory();
        // Snapshot before starting the turn: DroidComputerPlayer subtracts the engine-start
        // delay from the moving side's UCI clock, matching the independently running watchdog.
        int wTime = (int)Math.max(1, Math.min(Integer.MAX_VALUE, clock.remainingMs(true)));
        int bTime = (int)Math.max(1, Math.min(Integer.MAX_VALUE, clock.remainingMs(false)));
        int inc = (int)Math.min(Integer.MAX_VALUE, clock.incrementMs());
        clock.startTurn(whiteToMove);
        currentTurnStartedNs = System.nanoTime();
        final long turnToken = ++turnGeneration;
        int id;
        DroidComputerPlayer player;
        if (whiteToMove) {
            id = ++whiteSearchId;
            activeWhiteId = id;
            player = whitePlayer;
        } else {
            id = ++blackSearchId;
            activeBlackId = id;
            player = blackPlayer;
        }
        DroidComputerPlayer.SearchRequest request;
        if (tournament.timeMode() == TournamentManager.TimeMode.MOVE_PERIOD) {
            // Let UCI engines know how many of their moves remain before the next
            // replenishment (for example: go wtime ... btime ... movestogo 40).
            request = DroidComputerPlayer.SearchRequest.searchRequest(
                    id, System.currentTimeMillis(), history.first, history.second,
                    new Position(game.currPos()), game.haveDrawOffer(), wTime, bTime, 0, 0,
                    clock.movesToNextPeriod(whiteToMove), false, null,
                    whiteToMove ? whiteEngine.executableId : blackEngine.executableId, Integer.MAX_VALUE);
        } else {
            request = DroidComputerPlayer.SearchRequest.cetSearchRequest(
                    id, System.currentTimeMillis(), history.first, history.second,
                    new Position(game.currPos()), game.haveDrawOffer(), wTime, bTime, inc, inc,
                    whiteToMove ? whiteEngine.executableId : blackEngine.executableId);
        }
        // Arrow count is a display limit in plies along the main PV. It must never
        // change engine MultiPV or playing strength.
        request.setNumPV(1);
        request.diagnosticContext = "game=" + (pairing == null ? -1 : pairing.index) +
                " side=" + (whiteToMove ? "White" : "Black") +
                " engine=" + (whiteToMove ? whiteEngine.displayName : blackEngine.displayName);
        switch (tournament.timeMode()) {
            case MOVE_TIME: request.tournamentGoCommand = "go movetime " + Math.max(1, tournament.limitValue()); break;
            case DEPTH: request.tournamentGoCommand = "go depth " + Math.max(1, tournament.limitValue()); break;
            case NODES: request.tournamentGoCommand = "go nodes " + Math.max(1, tournament.limitValue()); break;
            case CLOCK: default: break;
        }
        (whiteToMove ? whiteAnalysisListener : blackAnalysisListener).beginSearch();
        currentTurnQueueSubmittedNs = System.nanoTime();
        TournamentDiagnostics.setPhase("worker_sync_and_search_dispatch", request.diagnosticContext);
        TournamentDiagnostics.record("WORKER", "search_request_queued", request.diagnosticContext +
                " searchId=" + id + " moves=" + history.second.size() + " fen=" + TextIO.toFEN(game.currPos()));
        player.queueSearchRequest(request);
        currentTurnQueueReturnedNs = System.nanoTime();
        TournamentDiagnostics.record("WORKER", "search_request_returned", request.diagnosticContext +
                " queueCallMs=" + ((currentTurnQueueReturnedNs - currentTurnQueueSubmittedNs) / 1_000_000L));
        if (usesClock()) startClockWatchdog(whiteToMove, turnToken);
    }

    /** Adjudicate flag fall even if an engine hangs and never emits bestmove. */
    private void startClockWatchdog(final boolean whiteToMove, final long turnToken) {
        Thread watchdog = new Thread(() -> {
            while (true) {
                synchronized (TournamentRunner.this) {
                    if (stopped || finished || paused || finalizingGame || turnToken != turnGeneration || game == null ||
                            game.getGameState() != Game.GameState.ALIVE || game.currPos().whiteMove != whiteToMove)
                        return;
                    if (usesClock() && clock.isExpired()) {
                        long timeoutNs = System.nanoTime();
                        long turnMs = currentTurnStartedNs == 0L ? -1L : Math.max(0L, (timeoutNs - currentTurnStartedNs) / 1_000_000L);
                        long preQueueMs = currentTurnQueueSubmittedNs == 0L || currentTurnStartedNs == 0L ? -1L :
                                Math.max(0L, (currentTurnQueueSubmittedNs - currentTurnStartedNs) / 1_000_000L);
                        long queueCallMs = currentTurnQueueReturnedNs == 0L || currentTurnQueueSubmittedNs == 0L ? -1L :
                                Math.max(0L, (currentTurnQueueReturnedNs - currentTurnQueueSubmittedNs) / 1_000_000L);
                        Log.e("CET-TournamentClock", "FLAG FALL side=" + (whiteToMove ? "white" : "black") +
                                " turnMs=" + turnMs + " remainingMs=" + clock.remainingMs(whiteToMove) +
                                " preQueueMs=" + preQueueMs + " queueCallMs=" + queueCallMs +
                                " pairing=" + (pairing == null ? -1 : pairing.index + 1) + " watchdog=true");
                        game.markTimeout(whiteToMove);
                        // A non-responsive engine may never answer stop; kill it so the next
                        // pairing can start a clean process instead of inheriting a stuck search.
                        (whiteToMove ? whitePlayer : blackPlayer).shutdownEngine();
                        turnGeneration++;
                        finishCurrentGame(resultForState(game.getGameState()));
                        return;
                    }
                }
                try {
                    long remainingMs = clock == null ? 0L : clock.remainingMs(whiteToMove);
                    // Avoid waking hundreds of times per second during normal engine searches.
                    // Deadline arithmetic still uses nanoTime in CetClock; this polling
                    // interval only bounds how quickly a non-responsive engine is noticed.
                    long sleepMs = remainingMs > 2000L ? 25L : (remainingMs > 250L ? 10L : 5L);
                    Thread.sleep(sleepMs);
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            }
        }, "CET-Clock-Watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    private synchronized void onSearchResult(boolean whiteEngineSide, int id, String cmd,
                                             boolean acceptedAtArrival, String analysisAtBestMove) {
        if (stopped || finished || paused || finalizingGame || game == null) return;
        if (whiteEngineSide ? id != activeWhiteId : id != activeBlackId) return;
        boolean whiteToMove = game.currPos().whiteMove;
        if (whiteToMove != whiteEngineSide) return;
        if (!acceptedAtArrival) {
            game.markTimeout(whiteToMove);
            turnGeneration++;
            finishCurrentGame(resultForState(game.getGameState()));
            return;
        }
        turnGeneration++; // Invalidate this turn's watchdog before changing the board.
        Position beforeMove = new Position(game.currPos());
        Pair<Boolean, Move> result = game.processString(cmd);
        if (result == null || !Boolean.TRUE.equals(result.first)) {
            // Illegal engine output is a loss for the engine that produced it.
            game.processString("resign");
            finishCurrentGame(resultForState(game.getGameState()));
            return;
        }
        lastMoveTimeMs = usesClock() ? clock.lastTurnElapsedMs() : Math.max(0, (System.nanoTime() - currentTurnStartedNs) / 1_000_000L);
        // Publish the exact final search snapshot before notifying the new position.
        // The UI reuses this callback for its per-ply graph sample; no extra search is run.
        if (analysisAtBestMove != null && !analysisAtBestMove.trim().isEmpty())
            listener.onEngineAnalysis(whiteEngineSide, analysisAtBestMove);
        addMoveAnalysisComment(whiteEngineSide, lastMoveTimeMs, analysisAtBestMove);
        if (result.second != null) {
            String san = TextIO.moveToString(beforeMove, result.second, false, false);
            if (san != null && !san.trim().isEmpty()) {
                recoveryMoves.add(san);
                recoveryComments.add(lastMoveComment());
                recoveryMoveClockMs.add(lastMoveRemainingTimeMs());
            }
        }
        recordPosition(lastMoveTimeMs);
        // Only a real board move is a stable resumable checkpoint. A terminal
        // non-move command (for example resign) is committed as a result below;
        // do not overwrite the prior playable position before that commit.
        if (result.second != null) persistActiveGameCheckpoint();
        if (fastWinPendingResult != null && !fastWinAwaitingPostMoveEval &&
                whiteEngineSide == fastWinConfirmingMoverWhite) {
            // The threshold-agreeing side has now completed its required move.
            // The now-to-move opponent is the only engine that can publish a fresh
            // evaluation of this exact resulting position without an extra search.
            fastWinAwaitingPostMoveEval = true;
            fastWinPostMoveEvalEngineWhite = !whiteEngineSide;
            fastWinPostMovePositionHash = game.currPos().zobristHash();
        }
        listener.onMoveTime(!game.currPos().whiteMove, lastMoveTimeMs, currentOpeningName);
        // The live UI already has the initial PGN and receives this exact move.
        // Avoid exporting the entire growing PGN on every ply while the next engine
        // search is starting; user-requested snapshots use currentPgn() on demand.
        notifyPosition(false);
        if (applyConfiguredDrawRules()) return;
        if (game.getGameState() != Game.GameState.ALIVE) {
            finishCurrentGame(resultForState(game.getGameState()));
            return;
        }
        if (result.second == null) {
            listener.onError("Engine returned a non-move command without ending the game: " + cmd, null);
            stop();
            return;
        }
        requestMove(game.currPos().whiteMove);
    }

    /** Last move's already-written PGN comment, retained across an interrupted game. */
    private String lastMoveComment() {
        try {
            Pair<java.util.List<GameTree.Node>, Integer> list = game.tree.getMoveList();
            if (list != null && list.first != null && !list.first.isEmpty()) {
                String comment = list.first.get(list.first.size() - 1).getPostComment();
                return comment == null ? "" : comment;
            }
        } catch (RuntimeException ignored) { }
        return "";
    }

    /**
     * Load and validate the last stable post-move snapshot. The starting FEN,
     * pairing identities, opening plies and final FEN are all checked before the
     * checkpoint is accepted; invalid checkpoints fall back to the assigned start.
     */
    private boolean restoreActiveGameCheckpoint() {
        final JSONObject checkpoint;
        try { checkpoint = tournament.loadActiveGameRecovery(); }
        catch (IOException error) {
            checkpointReadFailed = true;
            TournamentDiagnostics.recordError("RECOVERY", "checkpoint_read_failed", error);
            listener.onError("Could not read the saved in-progress game checkpoint. The tournament was not restarted from its opening.", error);
            stop();
            return false;
        }
        if (checkpoint == null) return false;
        try {
            if (checkpoint.optInt("version", 0) != 1 || checkpoint.optInt("pairingIndex", -1) != pairing.index ||
                    !whiteEngine.id.equals(checkpoint.optString("whiteEngineId", "")) ||
                    !blackEngine.id.equals(checkpoint.optString("blackEngineId", "")) ||
                    !recoveryStartFen.equals(checkpoint.optString("startingFen", ""))) {
                TournamentDiagnostics.record("RECOVERY", "stale_checkpoint_discarded", "game=" + pairing.index);
                tournament.clearActiveGameRecovery();
                return false;
            }
            JSONArray moves = checkpoint.getJSONArray("moves");
            JSONArray comments = checkpoint.optJSONArray("comments");
            JSONArray moveClockMs = checkpoint.optJSONArray("moveClockMs");
            int openingCount = checkpoint.optInt("openingPlies", 0);
            if (moves.length() > 10000 || openingCount < 0 || openingCount > moves.length())
                throw new JSONException("Invalid saved move count");
            String[] expectedOpening = pairing.openingSanLine == null || pairing.openingSanLine.trim().isEmpty()
                    ? new String[0] : pairing.openingSanLine.trim().split("\\s+");
            if (openingCount > expectedOpening.length)
                throw new JSONException("Saved opening does not match the active pairing");
            if (!recoveryStartFen.equals(TextIO.toFEN(game.currPos())))
                throw new JSONException("New game did not start at the checkpoint's saved FEN");
            recoveryMoves.clear();
            recoveryComments.clear();
            recoveryMoveClockMs.clear();
            synchronized (analysisHistoryLock) {
                positionHistory.clear(); whiteAnalysisHistory.clear(); blackAnalysisHistory.clear(); moveTimeHistory.clear();
                openingPliesApplied = 0;
            }
            if (openingCount == 0) recordPosition(0);
            for (int i = 0; i < moves.length(); i++) {
                String san = moves.getString(i);
                if (san == null || san.trim().isEmpty() || san.length() > 32)
                    throw new JSONException("Invalid SAN in recovery checkpoint");
                if (i < openingCount && !expectedOpening[i].equals(san))
                    throw new JSONException("Saved opening line differs from the assigned opening");
                Pair<Boolean, Move> result = game.processString(san);
                if (result == null || !Boolean.TRUE.equals(result.first) || result.second == null)
                    throw new JSONException("Illegal saved move at ply " + (i + 1));
                String comment = comments != null && i < comments.length() ? comments.optString(i, "") : "";
                if (!comment.isEmpty()) setLastMoveComment(comment);
                long moveClock = moveClockMs != null && i < moveClockMs.length() ? moveClockMs.optLong(i, -1L) : -1L;
                if (moveClock >= 0L) setLastMoveRemainingTimeMs((int)Math.min(Integer.MAX_VALUE, moveClock));
                recoveryMoves.add(san);
                recoveryComments.add(comment);
                recoveryMoveClockMs.add(moveClock);
                if (i + 1 == openingCount) {
                    synchronized (analysisHistoryLock) { openingPliesApplied = openingCount; }
                    recordPosition(0);
                } else if (i >= openingCount) {
                    recordPosition(0);
                }
            }
            if (openingCount == moves.length() && positionHistory.isEmpty()) {
                synchronized (analysisHistoryLock) { openingPliesApplied = openingCount; }
                recordPosition(0);
            }
            String actualFen = TextIO.toFEN(game.currPos());
            String expectedFen = checkpoint.optString("currentFen", "");
            if (expectedFen.isEmpty() || !expectedFen.equals(actualFen))
                throw new JSONException("Recovered position did not match the saved FEN");
            if (usesClock()) {
                long whiteMs = checkpoint.getLong("whiteMs");
                long blackMs = checkpoint.getLong("blackMs");
                int whiteMoves = checkpoint.optInt("whiteMoves", 0);
                int blackMoves = checkpoint.optInt("blackMoves", 0);
                clock.restoreState(whiteMs, blackMs, whiteMoves, blackMoves);
            }
            return true;
        } catch (Exception invalid) {
            TournamentDiagnostics.recordError("RECOVERY", "checkpoint_replay_rejected", invalid);
            try { resetGameForRecoveryFallback(); }
            catch (Exception resetError) {
                TournamentDiagnostics.recordError("RECOVERY", "could_not_reset_after_rejected_checkpoint", resetError);
                listener.onError("Could not reset the interrupted game after rejecting its recovery checkpoint", resetError);
                stop();
            }
            recoveryMoves.clear(); recoveryComments.clear(); recoveryMoveClockMs.clear();
            synchronized (analysisHistoryLock) {
                positionHistory.clear(); whiteAnalysisHistory.clear(); blackAnalysisHistory.clear(); moveTimeHistory.clear();
                openingPliesApplied = 0;
            }
            try { tournament.clearActiveGameRecovery(); }
            catch (IOException clearError) { TournamentDiagnostics.recordError("RECOVERY", "invalid_checkpoint_clear_failed", clearError); }
            return false;
        }
    }

    /** Rebuild a clean game root after a corrupt checkpoint replay, preserving PGN tags. */
    private void resetGameForRecoveryFallback() throws org.petero.droidfish.gamelogic.ChessParseError {
        TimeControlData timeControl = new TimeControlData();
        if (tournament.timeMode() == TournamentManager.TimeMode.MOVE_PERIOD)
            timeControl.setTimeControl((int)baseTimeMs, tournament.limitValue(), (int)baseTimeMs);
        else
            timeControl.setTimeControl((int)baseTimeMs, 0, (int)incrementMs);
        game = new Game(new EmptyPgnReceiver(), timeControl);
        game.setPos(TextIO.readFEN(recoveryStartFen));
        if (!recoveryVariantName.isEmpty()) game.tree.setTournamentVariant(recoveryVariantName);
        game.tree.setPlayerNames(whiteEngine.displayName, blackEngine.displayName);
        String eventType = tournament.format().name().toLowerCase(java.util.Locale.US).replace('_', ' ');
        String pgnTimeControl = tournament.timeMode() == TournamentManager.TimeMode.MOVE_PERIOD
                ? tournament.limitValue() + "/" + (baseTimeMs / 1000)
                : (baseTimeMs / 1000) + "+" + String.format(java.util.Locale.US, "%g", incrementMs / 1000.0);
        game.tree.setTournamentMetadata(tournament.pgnEventName(pairing), "DroidFish",
                pgnRoundNumber(pairing) + "." + gameNumberInRound(pairing), eventType, pgnTimeControl);
        game.tree.setTournamentDate(pairing.pgnDate);
        game.tree.setTournamentOpening(currentOpeningName);
    }

    private long lastMoveRemainingTimeMs() {
        try {
            Pair<java.util.List<GameTree.Node>, Integer> list = game.tree.getMoveList();
            if (list != null && list.first != null && !list.first.isEmpty()) {
                int value = list.first.get(list.first.size() - 1).getRemainingTimeMs();
                return value < 0 ? -1L : value;
            }
        } catch (RuntimeException ignored) { }
        return -1L;
    }

    private void setLastMoveRemainingTimeMs(int remainingMs) {
        try {
            Pair<java.util.List<GameTree.Node>, Integer> list = game.tree.getMoveList();
            if (list != null && list.first != null && !list.first.isEmpty())
                list.first.get(list.first.size() - 1).setRemainingTimeMs(remainingMs);
        } catch (RuntimeException ignored) { }
    }

    private void setLastMoveComment(String comment) {
        try {
            Pair<java.util.List<GameTree.Node>, Integer> list = game.tree.getMoveList();
            if (list != null && list.first != null && !list.first.isEmpty())
                list.first.get(list.first.size() - 1).setPostComment(comment);
        } catch (RuntimeException ignored) { }
    }

    /** Write only a small move/FEN/clock snapshot, never the full tournament manager. */
    private void persistActiveGameCheckpoint() {
        if (checkpointReadFailed || !recoveryGameReadyForCheckpoint || game == null || pairing == null ||
                recoveryStartFen == null || recoveryStartFen.isEmpty()) return;
        long checkpointStartedNs = System.nanoTime();
        try {
            JSONObject checkpoint = new JSONObject();
            checkpoint.put("version", 1);
            checkpoint.put("pairingIndex", pairing.index);
            checkpoint.put("whiteEngineId", whiteEngine == null ? "" : whiteEngine.id);
            checkpoint.put("blackEngineId", blackEngine == null ? "" : blackEngine.id);
            checkpoint.put("startingFen", recoveryStartFen);
            checkpoint.put("currentFen", TextIO.toFEN(game.currPos()));
            checkpoint.put("openingPlies", openingPliesApplied);
            JSONArray moves = new JSONArray();
            JSONArray comments = new JSONArray();
            JSONArray moveClockMs = new JSONArray();
            for (int i = 0; i < recoveryMoves.size(); i++) {
                moves.put(recoveryMoves.get(i));
                comments.put(i < recoveryComments.size() ? recoveryComments.get(i) : "");
                moveClockMs.put(i < recoveryMoveClockMs.size() ? recoveryMoveClockMs.get(i) : -1L);
            }
            checkpoint.put("moves", moves);
            checkpoint.put("comments", comments);
            checkpoint.put("moveClockMs", moveClockMs);
            if (usesClock() && clock != null) {
                checkpoint.put("whiteMs", clock.remainingMs(true));
                checkpoint.put("blackMs", clock.remainingMs(false));
                checkpoint.put("whiteMoves", clock.movesPlayed(true));
                checkpoint.put("blackMoves", clock.movesPlayed(false));
            }
            checkpoint.put("savedAt", System.currentTimeMillis());
            tournament.saveActiveGameRecovery(checkpoint);
            long elapsedMs = (System.nanoTime() - checkpointStartedNs) / 1_000_000L;
            TournamentDiagnostics.record("RECOVERY", "checkpoint_persisted", "game=" + pairing.index +
                    " plies=" + recoveryMoves.size() + " elapsedMs=" + elapsedMs);
        } catch (Exception error) {
            TournamentDiagnostics.recordError("RECOVERY", "checkpoint_write_failed", error);
        }
    }

    private String currentPgnMoves() {
        if (game == null || game.tree == null) return "";
        try {
            PGNOptions options = new PGNOptions();
            options.exp.comments = true;
            options.exp.clockInfo = true;
            options.exp.nag = true;
            options.exp.variations = false;
            options.exp.blackMoveNrAfterComment = false;
            return game.tree.toPGN(options);
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private String clockText(long ms) {
        long safe = Math.max(0, ms);
        if (safe < 60000) return String.format(java.util.Locale.US, "%.1f", safe / 1000.0);
        long tenths = safe / 100;
        return String.format(java.util.Locale.US, "%d:%02d.%d", tenths / 600, (tenths / 10) % 60, tenths % 10);
    }

    private String moveTimeText(long ms) {
        long safe = Math.max(0, ms);
        if (safe < 60000) return String.format(java.util.Locale.US, "%.2f", safe / 1000.0);
        return String.format(java.util.Locale.US, "%d:%02d.%02d", safe / 60000, (safe / 1000) % 60, (safe % 1000) / 10);
    }

    private void addCurrentMoveComment(String comment) {
        try {
            android.util.Pair<java.util.List<GameTree.Node>, Integer> list = game.tree.getMoveList();
            if (list != null && list.first != null && !list.first.isEmpty()) {
                GameTree.Node node = list.first.get(list.first.size() - 1);
                node.setPostComment(comment);
                // Opening/book plies are applied before the clock starts, so their
                // recorded remaining time is the unchanged initial clock value.
                if (clock != null && usesClock()) {
                    boolean whiteMoved = !game.currPos().whiteMove;
                    long remaining = clock.remainingMs(whiteMoved);
                    node.setRemainingTimeMs((int)Math.min(Integer.MAX_VALUE, Math.max(0L, remaining)));
                }
            }
        } catch (RuntimeException ignored) { }
    }

    private String commentField(String text, String key) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(
                "(?i)(?:^|\\s)" + java.util.regex.Pattern.quote(key) + "\\s*:\\s*([^\\s]+)").matcher(text);
        return matcher.find() ? matcher.group(1).trim() : "n/a";
    }

    private void addMoveAnalysisComment(boolean whiteMoved, long moveMs, String analysisAtBestMove) {
        try {
            android.util.Pair<java.util.List<GameTree.Node>, Integer> list = game.tree.getMoveList();
            if (list == null || list.first == null || list.first.isEmpty()) return;
            GameTree.Node node = list.first.get(list.first.size() - 1);
            String eval = "n/a", depth = "n/a", selDepth = "n/a", nodes = "n/a", nps = "n/a";
            if (analysisAtBestMove != null) {
                String flat = analysisAtBestMove.replace('\n', ' ');
                eval = commentField(flat, "Eval");
                depth = commentField(flat, "Depth");
                selDepth = commentField(flat, "SelDepth");
                if (depth.contains("/")) {
                    String[] depthParts = depth.split("/", 2);
                    depth = depthParts[0];
                    if ("n/a".equals(selDepth) && depthParts.length > 1) selDepth = depthParts[1];
                }
                nodes = commentField(flat, "Nodes");
                nps = commentField(flat, "NPS");
            }
            long remaining = clock == null || !usesClock() ? -1L : clock.remainingMs(whiteMoved);
            String pv = "";
            if (analysisAtBestMove != null) {
                String[] lines = analysisAtBestMove.split("\\r?\\n");
                for (int i = lines.length - 1; i >= 0; i--) {
                    String candidate = lines[i].trim();
                    if (!candidate.isEmpty() && !candidate.regionMatches(true, 0, "Engine WDL:", 0, 11) &&
                            !candidate.regionMatches(true, 0, "Eval:", 0, 5) &&
                            !candidate.regionMatches(true, 0, "WhiteWDL:", 0, 9)) {
                        pv = candidate.replaceFirst("(?i)^PV\\s*:\\s*", "");
                        break;
                    }
                }
            }
            if (usesClock() && remaining >= 0L)
                node.setRemainingTimeMs((int)Math.min(Integer.MAX_VALUE, remaining));
            // PGN comments keep only the compact move-analysis fields requested for
            // replay. WDL remains available in the live engine output, but is not
            // duplicated into every saved move comment. The engine-search-time
            // token (et...) was not requested; t... remains the move elapsed time.
            String compactDepth = "n/a".equals(depth) ? "?" : depth;
            if (!"n/a".equals(selDepth)) compactDepth += "/" + selDepth;
            String compactNodes = "n/a".equals(nodes) ? "?" : nodes.toLowerCase(java.util.Locale.US);
            String compactNps = "n/a".equals(nps) ? "?" : nps.toLowerCase(java.util.Locale.US);
            compactNps = compactNps.replaceAll("(?i)\\s*nodes?/s$", "");
            if (compactNps.endsWith("k")) compactNps = compactNps.substring(0, compactNps.length() - 1) + "knps";
            else if (compactNps.endsWith("m")) compactNps = compactNps.substring(0, compactNps.length() - 1) + "mnps";
            else if (!compactNps.endsWith("nps") && !"?".equals(compactNps)) compactNps += "nps";
            String compactClock = remaining < 0L ? "?" : clockText(remaining);
            String compactPv = firstTwoPvPlies(pv);
            String comment = ("n/a".equals(eval) ? "?" : eval) +
                    " d" + compactDepth + " n" + compactNodes + " " + compactNps +
                    " clk" + compactClock + " t" + moveTimeText(moveMs) +
                    (compactPv.isEmpty() ? "" : " " + compactPv);
            node.setPostComment(comment);
        } catch (RuntimeException ignored) { }
    }

    private String firstTwoPvPlies(String pv) {
        if (pv == null || pv.trim().isEmpty()) return "";
        String value = pv.trim().replaceFirst("(?i)^PV\\s*:\\s*", "")
                .replaceFirst("(?i)^eval\\s+[+-]?(?:M\\d+|\\d+(?:\\.\\d+)?)\\s*", "");
        String[] tokens = value.split("\\s+");
        StringBuilder out = new StringBuilder();
        int plies = 0;
        String pendingMoveNumber = "";
        for (String token : tokens) {
            if (token.isEmpty()) continue;
            if (token.matches("\\d+\\.{1,3}")) {
                pendingMoveNumber = token;
                continue;
            }
            if (token.matches("(?i)(EngineWDL|WhiteWDL):.*")) break;
            java.util.regex.Matcher numbered = java.util.regex.Pattern.compile("^(\\d+\\.{1,3})(.+)$").matcher(token);
            String san = token;
            String number = pendingMoveNumber;
            pendingMoveNumber = "";
            if (numbered.matches()) {
                number = numbered.group(1);
                san = numbered.group(2);
            }
            if (out.length() > 0) out.append(' ');
            if (!number.isEmpty()) out.append(number);
            out.append(san);
            if (++plies >= 2) break;
        }
        return out.toString();
    }

    private void notifyPosition() { notifyPosition(true); }

    private void notifyPosition(boolean includeFullPgn) {
        if (game == null || pairing == null || whiteEngine == null || blackEngine == null) return;
        // Keep each engine's most recent score across moves. Only the side to move is
        // searching at a time, so clearing both scores here would make agreement
        // impossible: the inactive engine cannot produce a fresh score for this ply.
        CetClock activeClock = clock;
        long whiteMs = activeClock == null || !usesClock() ? 0 : activeClock.remainingMs(true);
        long blackMs = activeClock == null || !usesClock() ? 0 : activeClock.remainingMs(false);
        listener.onPositionChanged(new Position(game.currPos()), game.currPos().whiteMove,
                whiteMs, blackMs, whiteEngine.displayName, blackEngine.displayName,
                includeFullPgn ? currentPgnMoves() : null, game.getLastMove());
    }

    /** Capture a complete PGN only when the user asks for a live-game snapshot. */
    public synchronized String currentPgn() {
        return game == null ? "" : currentPgnMoves();
    }

    private String terminationForState(Game.GameState state) {
        switch (state) {
            case TIMEOUT_WHITE: case TIMEOUT_BLACK: return "time forfeit";
            case WHITE_MATE: case BLACK_MATE: return "checkmate";
            case RESIGN_WHITE: case RESIGN_BLACK: return "resignation";
            case WHITE_STALEMATE: case BLACK_STALEMATE: return "stalemate";
            case DRAW_REP: return "threefold repetition";
            case DRAW_50: return "50-move rule";
            case DRAW_NO_MATE: return "insufficient mating material";
            case DRAW_AGREE: return "draw agreement";
            default: return "adjudication";
        }
    }

    private TournamentManager.Outcome resultForState(Game.GameState state) {
        switch (state) {
            case WHITE_MATE:
            case RESIGN_BLACK:
            case TIMEOUT_BLACK: return TournamentManager.Outcome.WHITE_WIN;
            case BLACK_MATE:
            case RESIGN_WHITE:
            case TIMEOUT_WHITE: return TournamentManager.Outcome.BLACK_WIN;
            case WHITE_STALEMATE:
            case BLACK_STALEMATE:
            case DRAW_REP:
            case DRAW_50:
            case DRAW_NO_MATE:
            case DRAW_AGREE: return TournamentManager.Outcome.DRAW;
            default: return TournamentManager.Outcome.UNFINISHED;
        }
    }

    private void finishCurrentGame(TournamentManager.Outcome outcome) {
        finishCurrentGame(outcome, null);
    }

    private synchronized void finishCurrentGame(TournamentManager.Outcome outcome, String explicitReason) {
        if (stopped || finished || pairing == null || finalizingGame || outcome == TournamentManager.Outcome.UNFINISHED) return;
        clearFastWinPending();
        finalizingGame = true;
        turnGeneration++;
        if (clock != null) clock.pause();

        final boolean wasHumanAdjudication = humanAdjudication;
        final String stateReason = terminationForState(game.getGameState());
        final String resultReason = explicitReason != null && !explicitReason.trim().isEmpty() ? explicitReason :
                (wasHumanAdjudication ? "automatic evaluation adjudication" : stateReason);
        final TournamentManager.Pairing announcedPairing = pairing;
        gameResultPendingNs = System.nanoTime();
        TournamentDiagnostics.record("RESULT", "game_result_pending",
                "game=" + announcedPairing.index + " outcome=" + outcome + " reason=" + resultReason);
        // Publish the result label before engine stop handling and durable storage;
        // the user sees the outcome while the finalizer completes the commit.
        try { listener.onGameResultPending(announcedPairing, outcome, resultReason); }
        catch (RuntimeException callbackError) {
            TournamentDiagnostics.recordError("RESULT", "pending_result_callback_failed", callbackError);
        }
        long stopSearchStartedNs = System.nanoTime();
        whitePlayer.stopSearch();
        blackPlayer.stopSearch();
        long stopSearchMs = (System.nanoTime() - stopSearchStartedNs) / 1_000_000L;
        TournamentDiagnostics.record("RESULT", "engine_stop_requests_sent",
                "game=" + announcedPairing.index + " elapsedMs=" + stopSearchMs);
        game.tree.setTournamentTermination(wasHumanAdjudication ? "adjudication" : resultReason);
        humanAdjudication = false;

        // Snapshot stable references and scalar metadata. The game is frozen while
        // finalizingGame is true, so PGN serialization can safely run without holding
        // this monitor and without blocking clock/UI readers.
        final GameTree completedTree = game.tree;
        final TournamentManager.Pairing completedPairing = pairing;
        final int completedIndex = pairing.index;
        final double completedWhiteEval = latestWhiteEvalPawns;
        final double completedBlackEval = latestBlackEvalPawns;

        Thread finalizer = new Thread(() -> {
            final String pgn;
            try {
                long pgnStartNs = System.nanoTime();
                String completedPgn = completedTree.toPGN(pgnOptions);
                long pgnBuildMs = (System.nanoTime() - pgnStartNs) / 1_000_000L;
                TournamentDiagnostics.record("RESULT", "pgn_serialization_finished", "game=" + completedIndex +
                        " elapsedMs=" + pgnBuildMs + " chars=" + completedPgn.length());
                long saveStartNs = System.nanoTime();
                tournament.recordResultAndSelectNext(completedIndex, outcome, completedPgn, completedWhiteEval, completedBlackEval);
                try { tournament.clearActiveGameRecovery(); }
                catch (IOException clearError) { TournamentDiagnostics.recordError("RECOVERY", "completed_checkpoint_clear_failed", clearError); }
                gameResultCommittedNs = System.nanoTime();
                long pendingToCommitMs = gameResultPendingNs == 0L ? -1L :
                        Math.max(0L, (gameResultCommittedNs - gameResultPendingNs) / 1_000_000L);
                TournamentDiagnostics.record("RESULT", "game_result_committed", "game=" + completedIndex +
                        " outcome=" + outcome + " pendingToCommitMs=" + pendingToCommitMs +
                        " pgnBuildMs=" + pgnBuildMs + " storageCommitMs=" +
                        ((gameResultCommittedNs - saveStartNs) / 1_000_000L));
                long resultSaveMs = (gameResultCommittedNs - saveStartNs) / 1_000_000L;
                if (pgnBuildMs >= 100L || resultSaveMs >= 100L)
                    Log.w("CET-TournamentSave", "Game " + (completedIndex + 1) +
                            " finalization pgnBuild=" + pgnBuildMs + "ms resultSave=" + resultSaveMs + "ms");
                pgn = completedPgn;
            } catch (IOException | JSONException | RuntimeException error) {
                TournamentDiagnostics.recordError("RESULT", "game_result_save_failed", error);
                stop();
                synchronized (TournamentRunner.this) {
                    finalizingGame = false;
                    TournamentRunner.this.notifyAll();
                }
                listener.onError("Could not save tournament result", error);
                return;
            }

            synchronized (TournamentRunner.this) {
                if (pairing == completedPairing) pairing = null;
            }
            // Listener implementations marshal display work to the UI. Automatic PGN
            // export now also runs on this worker instead of the Android main thread.
            long callbackStartNs = System.nanoTime();
            try {
                listener.onGameFinished(completedPairing, outcome, pgn, resultReason);
            } catch (RuntimeException callbackError) {
                stop();
                listener.onError("Tournament result was saved, but the result display callback failed", callbackError);
            } finally {
                long callbackMs = (System.nanoTime() - callbackStartNs) / 1_000_000L;
                TournamentDiagnostics.record("RESULT", "result_callback_dispatched", "game=" + completedIndex +
                        " elapsedMs=" + callbackMs);
                if (callbackMs >= 100L)
                    Log.w("CET-TournamentSave", "Game " + (completedIndex + 1) +
                            " result callback/PGN export=" + callbackMs + "ms");
                synchronized (TournamentRunner.this) {
                    finalizingGame = false;
                    nextGamePending = true;
                    TournamentRunner.this.notifyAll();
                }
            }

            // Keep the result visible for at least 500 ms. A pause or stop during the
            // write prevents auto-advancing; resume() will start the next pairing.
            Thread advance = new Thread(() -> {
                try { Thread.sleep(500); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                startPendingNextGame();
            }, "Tournament-Next-Game");
            advance.setDaemon(true);
            advance.start();
        }, "Tournament-Game-Finalizer");
        finalizer.setDaemon(true);
        finalizer.start();
    }

    private void startPendingNextGame() {
        synchronized (this) {
            if (stopped || finished || paused || finalizingGame || !nextGamePending) return;
            nextGamePending = false;
        }
        startNextGame();
    }

    private synchronized void clearFastWinPending() {
        fastWinPendingResult = null;
        fastWinConfirmingMoverWhite = false;
        fastWinAwaitingPostMoveEval = false;
        fastWinPostMoveEvalEngineWhite = false;
        fastWinPostMovePositionHash = 0L;
    }

    private boolean agreesWithFastWinResult(String result, double eval) {
        if (!Double.isFinite(eval) || result == null) return false;
        return "1-0".equals(result) ? eval >= autoWinThreshold : eval <= -autoWinThreshold;
    }

    private void scheduleEngineRuleChecks(boolean reportingWhiteEngine, long reportingPositionHash,
                                          boolean checkEvaluationDraw) {
        if (!fastWinEnabled && (!drawRulesEnabled || !checkEvaluationDraw)) return;
        try {
            engineRuleExecutor.execute(() -> {
                if (fastWinEnabled)
                    checkFastWinRule(reportingWhiteEngine, reportingPositionHash);
                if (drawRulesEnabled && checkEvaluationDraw)
                    checkEvaluationDrawRule();
            });
        } catch (RejectedExecutionException ignored) {
            // The runner has been stopped; queued callbacks must not restart rule work.
        }
    }

    private void checkFastWinRule(boolean reportingWhiteEngine, long reportingPositionHash) {
        synchronized (TournamentRunner.this) {
            if (!fastWinEnabled || stopped || finished || paused || finalizingGame || game == null || pairing == null) return;
            // Only a fresh PV for the exact live position and its side-to-move can
            // trigger or confirm the rule. Late callbacks from a previous search
            // must never adjudicate a newer board position.
            if (reportingPositionHash == 0L || reportingPositionHash != game.currPos().zobristHash() ||
                    reportingWhiteEngine != game.currPos().whiteMove) return;
            if (game.currPos().fullMoveCounter < ruleStartFullMove) {
                clearFastWinPending();
                return;
            }
            double whiteEval = latestWhiteEvalPawns;
            double blackEval = latestBlackEvalPawns;

            if (fastWinPendingResult != null && fastWinAwaitingPostMoveEval) {
                // Only accept a fresh PV from the opponent's search on the exact
                // post-confirmation position. A stale pre-move score cannot win.
                if (reportingWhiteEngine != fastWinPostMoveEvalEngineWhite ||
                        game.currPos().zobristHash() != fastWinPostMovePositionHash) return;
                double freshEval = reportingWhiteEngine ? whiteEval : blackEval;
                String confirmedResult = fastWinPendingResult;
                if (!agreesWithFastWinResult(confirmedResult, freshEval)) {
                    clearFastWinPending();
                    return;
                }
                double reasonEval = freshEval;
                clearFastWinPending();
                turnGeneration++;
                if (clock != null) clock.pause();
                // finishCurrentGame() publishes the result before requesting engine stops.
                // Avoid a second stop request here, which can block behind an engine callback.
                humanAdjudication = false;
                game.adjudicateTournament(confirmedResult);
                TournamentManager.Outcome outcome = "1-0".equals(confirmedResult)
                        ? TournamentManager.Outcome.WHITE_WIN : TournamentManager.Outcome.BLACK_WIN;
                finishCurrentGame(outcome, String.format(java.util.Locale.US,
                        "both engines agreed; post-move evaluation remained %+.2f (threshold %+.2f)",
                        reasonEval, "1-0".equals(confirmedResult) ? autoWinThreshold : -autoWinThreshold));
                return;
            }

            if (fastWinPendingResult != null) {
                // Both engines already agreed at the trigger position. Do not
                // adjudicate (or cancel on a transient in-search update) until
                // the side that is currently moving has completed its move.
                return;
            }

            if (!Double.isFinite(whiteEval) || !Double.isFinite(blackEval)) return;
            String agreedResult = null;
            if (whiteEval >= autoWinThreshold && blackEval >= autoWinThreshold) agreedResult = "1-0";
            else if (whiteEval <= -autoWinThreshold && blackEval <= -autoWinThreshold) agreedResult = "0-1";
            if (agreedResult == null) return;

            // Do not adjudicate at the instant the two scores cross the threshold.
            // The engine currently on move must be allowed to make its move first.
            fastWinPendingResult = agreedResult;
            fastWinConfirmingMoverWhite = game.currPos().whiteMove;
            fastWinAwaitingPostMoveEval = false;
        }
    }

    private void checkEvaluationDrawRule() {
        // This callback runs on engineRuleExecutor, after the originating Player
        // monitor has been released. Take the Runner lock for a consistent game,
        // clock and evaluation snapshot, preserving the Runner -> Player lock order.
        synchronized (TournamentRunner.this) {
            if (!drawRulesEnabled || stopped || finished || paused || game == null || pairing == null) return;
            double w = latestWhiteEvalPawns, b = latestBlackEvalPawns;
            if (!Double.isFinite(w) || !Double.isFinite(b)) return;
            int fullMove = game.currPos().fullMoveCounter;
            if (fullMove < ruleStartFullMove || fullMove == evalDrawLastFullMove) return;
            // Count one completed full move only when both independent engine evaluations are in range.
            if (Math.abs(w) <= evalDrawScore && Math.abs(b) <= evalDrawScore) evalDrawConsecutive++;
            else evalDrawConsecutive = 0;
            evalDrawLastFullMove = fullMove;
            if (evalDrawConsecutive < evalDrawCondition) return;
            turnGeneration++; if (clock != null) clock.pause();
            // finishCurrentGame() handles engine stop after publishing the result.
            humanAdjudication = false;
            game.adjudicateTournament("1/2-1/2");
            finishCurrentGame(TournamentManager.Outcome.DRAW, String.format(java.util.Locale.US,
                    "evaluation draw: both engines within ±%.2f for %d consecutive full moves", evalDrawScore, evalDrawCondition));
        }
    }

    private final class EngineListener implements SearchListener {
        private final boolean white;
        private volatile String diagnosticContext = "";
        private volatile boolean readySeen;
        private volatile long engineStartNs;
        EngineListener(boolean white) { this.white = white; }
        void prepareEngineStart(String context, boolean alreadyLoaded) {
            diagnosticContext = context == null ? "" : context;
            readySeen = alreadyLoaded;
            engineStartNs = System.nanoTime();
            TournamentDiagnostics.record("ENGINE", "startup_monitor_armed", diagnosticContext + " alreadyLoaded=" + alreadyLoaded);
        }
        boolean isReadySeen() { return readySeen; }
        @Override public void notifyEngineReady() {
            readySeen = true;
            TournamentDiagnostics.record("ENGINE", "uci_ready", diagnosticContext +
                    " elapsedMs=" + ((System.nanoTime() - engineStartNs) / 1_000_000L));
        }
        private volatile int lastDepth;
        private volatile long lastNodes;
        private volatile int lastNps;
        private volatile int lastSelDepth;
        private volatile int lastHashFull;
        private volatile int lastTimeMs;
        private volatile boolean hasNativeWdl;
        private volatile int lastWdlWin, lastWdlDraw, lastWdlLoss;
        private volatile String lastPv = "";
        private volatile boolean hasCurrentSearchInfo;
        private volatile boolean hasCurrentSearchOutput;
        private volatile boolean hasCurrentSearchStats;
        // Per-field validity survives beginSearch(). A new search may initially
        // report only depth or an empty/book line; that must not erase the last
        // usable panel values with n/a placeholders.
        private volatile boolean hasValidSearchSnapshot;
        private volatile boolean hasValidNodes;
        private volatile boolean hasValidNps;
        private volatile boolean hasValidTime;
        private volatile boolean hasValidHash;
        // Keep the newest raw PV and format it only when the UI snapshot is due.
        // PV callbacks can arrive much faster than a human can read them.
        private Position pendingPvPosition;
        private SearchListener.PvInfo pendingPvInfo;
        private ArrayList<SearchListener.PvInfo> pendingPvInfos = new ArrayList<>();
        private boolean pendingVariationHintsNeedsPublish;
        private boolean pendingPvNeedsFormatting;
        private long lastPublishNs;
        private static final long ANALYSIS_PUBLISH_INTERVAL_NS = 250_000_000L;

        void beginSearch() {
            // Keep the most recent valid panel values visible while this engine's
            // next turn is starting. Current-search flags are reset, but cached PV,
            // score, depth and statistics are replaced only by fresh engine output.
            hasCurrentSearchOutput = false;
            hasCurrentSearchStats = false;
            pendingPvPosition = null;
            pendingPvInfo = null;
            pendingPvInfos.clear();
            pendingVariationHintsNeedsPublish = false;
            pendingPvNeedsFormatting = false;
            lastPublishNs = 0;
            hasCurrentSearchInfo = false;
            // Retain the last completed output until this engine publishes a fresh PV.
            // This flag is per listener, so White and Black outputs remain independent.
        }

        String snapshotForMove() {
            // If this search ended before it produced any usable PV or search stats
            // (for example a book move), preserve the last valid engine panel output
            // rather than replacing it with an n/a-only snapshot.
            if (!hasCurrentSearchOutput && !hasCurrentSearchStats) {
                synchronized (analysisHistoryLock) {
                    String previous = white ? latestWhiteAnalysis : latestBlackAnalysis;
                    if (previous != null && !previous.trim().isEmpty()) return previous;
                }
                return "Eval: n/a Depth: n/a Nodes: n/a NPS: n/a";
            }
            // Flush the most recent depth/PV/stats before writing the PGN comment.
            // Engines can publish valid depth/nodes/NPS/time without a usable PV;
            // those measurements still belong in PGN and the tournament graph.
            publishAnalysis(true);
            return white ? latestWhiteAnalysis : latestBlackAnalysis;
        }

        private boolean isCurrentSearch(int id) {
            return !stopped && !finished && !finalizingGame && (white ? id == activeWhiteId : id == activeBlackId);
        }
        @Override public void notifyDepth(int id, int depth) {
            if (!isCurrentSearch(id)) return;
            if (depth > 0) lastDepth = depth;
            hasCurrentSearchInfo = true;
            // Depth may be the first partial info token for a new search. Do not
            // publish a header full of n/a fields until PV or numeric stats arrive.
        }
        @Override public void notifyCurrMove(int id, Position pos, Move move, int moveNr) { }
        @Override public void notifyPV(int id, Position pos, ArrayList<PvInfo> pvInfo, Move ponderMove) {
            if (!isCurrentSearch(id)) return;
            if (pvInfo == null || pvInfo.isEmpty()) return;
            PvInfo pv = pvInfo.get(0);
            if (pv == null) return;

            boolean hasUsablePv = pv.pv != null && !pv.pv.isEmpty();
            boolean hasNewMeasurement = false;
            if (pv.hasWdl) {
                hasNativeWdl = true;
                lastWdlWin = pv.wdlWin;
                lastWdlDraw = pv.wdlDraw;
                lastWdlLoss = pv.wdlLoss;
                hasNewMeasurement = true;
            }

            if (hasUsablePv) {
                hasCurrentSearchOutput = true;
                hasValidSearchSnapshot = true;

                // Retain every newest engine measurement and evaluation for rules
                // and the final PGN snapshot, but defer expensive SAN formatting.
                int whitePerspectiveScore = (pos != null && pos.whiteMove) ? pv.score : -pv.score;
                double evalPawns = pv.isMate ? (whitePerspectiveScore >= 0 ? 1000.0 : -1000.0)
                        : whitePerspectiveScore / 100.0;
                if (white) latestWhiteEvalPawns = evalPawns; else latestBlackEvalPawns = evalPawns;
                // processEngineOutput() invokes SearchListener while holding the player
                // monitor. Do not acquire the runner monitor here; the runner can be
                // dispatching the next search while holding its own monitor and waiting
                // for this player. Queue both rules after this callback returns.
                scheduleEngineRuleChecks(white, pos == null ? 0L : pos.zobristHash(), !pv.isMate);
                if (pv.depth > 0) lastDepth = pv.depth;
                if (pv.nodes > 0) { lastNodes = pv.nodes; hasValidNodes = true; }
                if (pv.nps > 0) { lastNps = pv.nps; hasValidNps = true; }
                if (pv.seldepth > 0) lastSelDepth = pv.seldepth;
                if (pv.hash > 0) { lastHashFull = pv.hash; hasValidHash = true; }
                if (pv.time > 0) { lastTimeMs = pv.time; hasValidTime = true; }
                hasCurrentSearchStats = true;
                if (pv.hasWdl) hasNativeWdl = true;
                // DroidComputerPlayer creates a fresh PvInfo snapshot for
                // each UCI info line. Retain that object directly instead of cloning
                // the Position and allocating another copy of every PV Move here.
                pendingPvPosition = pos;
                pendingPvInfo = pv;
                // Tournament play is single-PV. Discard any secondary lines that an
                // engine may emit despite the UCI MultiPV=1 request; arrows follow
                // consecutive plies from this main PV only.
                pendingPvInfos = new ArrayList<>();
                pendingPvInfos.add(pv);
                pendingVariationHintsNeedsPublish = true;
                pendingPvNeedsFormatting = true;
                hasCurrentSearchInfo = true;
                hasNewMeasurement = true;
            } else if (pv.hasWdl) {
                // A WDL-only info record is still useful, but it has no new score or
                // PV. Keep the previous evaluation, depth and variation intact.
                hasCurrentSearchStats = true;
                hasCurrentSearchInfo = true;
                hasValidSearchSnapshot = true;
            }
            if (hasNewMeasurement) publishAnalysis(false);
        }
        @Override public void notifyStats(int id, long nodes, int nps, long tbHits, int hash, int time, int seldepth) {
            if (!isCurrentSearch(id)) return;
            boolean hasNewMeasurement = false;
            if (nodes > 0) { lastNodes = nodes; hasValidNodes = true; hasNewMeasurement = true; }
            if (nps > 0) { lastNps = nps; hasValidNps = true; hasNewMeasurement = true; }
            if (seldepth > 0) lastSelDepth = seldepth;
            if (hash > 0) { lastHashFull = hash; hasValidHash = true; hasNewMeasurement = true; }
            if (time > 0) { lastTimeMs = time; hasValidTime = true; hasNewMeasurement = true; }
            if (!hasNewMeasurement) return;
            hasCurrentSearchInfo = true;
            hasCurrentSearchStats = true;
            hasValidSearchSnapshot = true;
            publishAnalysis(false);
        }
        @Override public void notifyBookInfo(int id, String bookInfo, ArrayList<Move> moveList, String eco, int distToEcoTree) {
            if (!isCurrentSearch(id)) return;
            if (bookInfo != null && !bookInfo.isEmpty()) {
                // Show book information only before this engine has produced any
                // measured analysis. On later turns, a book/empty callback must not
                // replace the last valid evaluation and statistics with n/a values.
                if (hasValidSearchSnapshot && !lastPv.startsWith("Book:")) return;
                hasCurrentSearchOutput = true;
                lastPv = "Book: " + bookInfo;
                pendingPvNeedsFormatting = false;
                hasCurrentSearchInfo = true;
                publishAnalysis(false);
            }
        }

        private String compactCount(long value) {
            if (value >= 1_000_000) return String.format(java.util.Locale.US, "%.1fM", value / 1_000_000.0);
            if (value >= 1_000) return String.format(java.util.Locale.US, "%.0fK", value / 1_000.0);
            return Long.toString(value);
        }
        private void publishAnalysis(boolean force) {
            if (stopped || finished || (!hasCurrentSearchOutput && !hasCurrentSearchInfo)) return;
            long nowNs = System.nanoTime();
            if (!force && lastPublishNs != 0 && nowNs - lastPublishNs < ANALYSIS_PUBLISH_INTERVAL_NS) return;
            lastPublishNs = nowNs;
            if (pendingPvNeedsFormatting) {
                StringBuilder line = new StringBuilder();
                SearchListener.PvInfo pv = pendingPvInfo;
                if (pendingPvPosition != null && pv != null && pv.pv != null) {
                    Position cursor = new Position(pendingPvPosition);
                    for (Move move : pv.pv) {
                        boolean whiteToMove = cursor.whiteMove;
                        int moveNumber = cursor.fullMoveCounter;
                        String san = TextIO.moveToString(cursor, move, false, false);
                        if (line.length() > 0) line.append(' ');
                        if (whiteToMove) line.append(moveNumber).append('.').append(san);
                        else {
                            if (line.length() == 0) line.append(moveNumber).append("...");
                            line.append(san);
                        }
                        cursor.makeMove(move, new org.petero.droidfish.gamelogic.UndoInfo());
                    }
                }
                int pvScore = pv == null ? 0 : ((pendingPvPosition != null && pendingPvPosition.whiteMove) ? pv.score : -pv.score);
                boolean pvIsMate = pv != null && pv.isMate;
                String scoreText = pvIsMate ?
                        (pvScore >= 0 ? "+M" : "-M") + Math.abs(pvScore) :
                        String.format(java.util.Locale.US, "%+.2f", pvScore / 100.0);
                lastPv = "eval " + scoreText + (line.length() == 0 ? "" : "  " + line);
                pendingPvNeedsFormatting = false;
            }
            String score = "—";
            String pvLine = "";
            if (lastPv.startsWith("eval ")) {
                String body = lastPv.substring(5).trim();
                int separator = body.indexOf("  ");
                score = separator >= 0 ? body.substring(0, separator).trim() : body;
                pvLine = separator >= 0 ? body.substring(separator).trim() : "";
            } else if (!lastPv.isEmpty()) {
                pvLine = lastPv;
            }
            String nodes = hasValidNodes ? compactCount(lastNodes) : "n/a";
            String nps = hasValidNps ? compactCount(lastNps) : "n/a";
            String depthText = lastDepth > 0 ? Integer.toString(lastDepth) : "n/a";
            if (lastDepth > 0 && lastSelDepth > 0) depthText += "/" + lastSelDepth;
            String timeText = hasValidTime
                    ? String.format(java.util.Locale.US, "%.2fs", Math.max(0, lastTimeMs) / 1000.0) : "n/a";
            String variation = pvLine == null ? "" : pvLine.trim();
            String header = "Eval: " + score + "    Depth: " + depthText + "    Nodes: " + nodes +
                    "    NPS: " + nps + "    Time: " + timeText +
                    (hasValidHash ? "    Hash: " + String.format(java.util.Locale.US, "%.1f%%", lastHashFull / 10.0) : "");
            String engineWdlLine = hasNativeWdl ? "\nEngine WDL: W: " + String.format(java.util.Locale.US, "%.1f%%", lastWdlWin / 10.0) +
                    " D: " + String.format(java.util.Locale.US, "%.1f%%", lastWdlDraw / 10.0) +
                    " L: " + String.format(java.util.Locale.US, "%.1f%%", lastWdlLoss / 10.0) : "";
            String text = header + engineWdlLine + (variation.length() == 0 ? "" : "\n" + variation);
            if (pendingVariationHintsNeedsPublish && pendingPvPosition != null) {
                ArrayList<Move> hints = new ArrayList<>();
                // Cache the full eight-ply main line regardless of the current
                // display selector. The selector is applied only by the board UI,
                // so increasing 1 -> 8 redraws the same PV and never requests
                // additional engine variations or a new search.
                final int cachedPlyLimit = 8;
                SearchListener.PvInfo mainPv = pendingPvInfos.isEmpty() ? pendingPvInfo : pendingPvInfos.get(0);
                if (mainPv != null && mainPv.pv != null) {
                    for (int ply = 0; ply < mainPv.pv.size() && ply < cachedPlyLimit; ply++) {
                        Move move = mainPv.pv.get(ply);
                        if (move == null) break;
                        hints.add(move);
                    }
                }
                listener.onEngineVariationHints(white, pendingPvPosition.zobristHash(), hints);
                pendingVariationHintsNeedsPublish = false;
            }
            synchronized (analysisHistoryLock) {
                if (white) latestWhiteAnalysis = text; else latestBlackAnalysis = text;
                if (!positionHistory.isEmpty() && reviewPly < 0) {
                    int last = positionHistory.size() - 1;
                    if (white) whiteAnalysisHistory.set(last, text); else blackAnalysisHistory.set(last, text);
                }
            }
            listener.onEngineAnalysis(white, text);
        }
        @Override public void notifySearchResult(int id, String cmd, Move ponder) {
            notifySearchResult(id, cmd, ponder, System.nanoTime());
        }
        @Override public void notifySearchResult(int id, String cmd, Move ponder, long arrivalNs) {
            // Use the monotonic timestamp recorded by the engine reader immediately after
            // it received the complete bestmove line, before analysis flush or UI work.
            int activeId = white ? activeWhiteId : activeBlackId;
            CetClock activeClock = clock;
            long remainingBeforeArrival = activeClock == null || !usesClock() ? -1L : activeClock.remainingMs(white);
            boolean acceptedAtArrival = !stopped && !finished && !paused && id == activeId && activeClock != null &&
                    (!usesClock() || activeClock.acceptMove(white, arrivalNs));
            long turnElapsedMs = currentTurnStartedNs == 0L ? -1L : Math.max(0L, (arrivalNs - currentTurnStartedNs) / 1_000_000L);
            long requestSubmitDelayMs = currentTurnQueueSubmittedNs == 0L || currentTurnStartedNs == 0L ? -1L :
                    Math.max(0L, (currentTurnQueueSubmittedNs - currentTurnStartedNs) / 1_000_000L);
            long queueCallMs = currentTurnQueueReturnedNs == 0L || currentTurnQueueSubmittedNs == 0L ? -1L :
                    Math.max(0L, (currentTurnQueueReturnedNs - currentTurnQueueSubmittedNs) / 1_000_000L);
            if (!acceptedAtArrival || remainingBeforeArrival >= 0L && remainingBeforeArrival <= 10000L) {
                Log.w("CET-TournamentClock", "BESTMOVE side=" + (white ? "white" : "black") + " accepted=" + acceptedAtArrival +
                        " remainingBeforeMs=" + remainingBeforeArrival + " turnElapsedMs=" + turnElapsedMs +
                        " requestSubmitDelayMs=" + requestSubmitDelayMs + " queueCallMs=" + queueCallMs +
                        " pairing=" + (pairing == null ? -1 : pairing.index + 1));
            }
            // Freeze this search's final analysis on bestmove, before deferred result
            // handling can start another turn or receive any late engine notifications.
            final String analysisAtBestMove = snapshotForMove();
            // DroidComputerPlayer invokes listeners before it returns its state to IDLE.
            // Defer board/result handling so old-search cleanup cannot overwrite a new search.
            DroidComputerPlayer player = white ? whitePlayer : blackPlayer;
            Thread worker = new Thread(() -> {
                long syncStartedNs = System.nanoTime();
                boolean syncDelayLogged = false;
                try {
                    while (player.computerBusy()) {
                        if (!syncDelayLogged && System.nanoTime() - syncStartedNs >= 2_000_000_000L) {
                            syncDelayLogged = true;
                            TournamentDiagnostics.record("WORKER_SYNC", "search_result_wait_still_pending",
                                    diagnosticContext + " searchId=" + id + " command=" + cmd + " waitedMs=2000+");
                        }
                        Thread.sleep(2);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                long syncWaitMs = (System.nanoTime() - syncStartedNs) / 1_000_000L;
                if (syncWaitMs >= 25L) TournamentDiagnostics.record("WORKER_SYNC", "search_result_wait_complete",
                        diagnosticContext + " waitedMs=" + syncWaitMs);
                onSearchResult(white, id, cmd, acceptedAtArrival, analysisAtBestMove);
            }, "CET-Tournament-Result");
            worker.start();
        }
        @Override public void notifyEngineName(String engineName) { }
        @Override public void reportEngineError(String errMsg) {
            TournamentDiagnostics.record("ENGINE", "engine_reported_error", diagnosticContext + " message=" + errMsg);
            TournamentManager.Engine engine = white ? whiteEngine : blackEngine;
            String side = white ? "White" : "Black";
            String engineName = engine == null ? "unknown engine" : engine.displayName;
            listener.onError(side + " engine '" + engineName + "': " + errMsg, null);
        }
        @Override public void notifyEngineInitialized() {
            // Record the completed UCI initialization before restoring per-engine options.
            // Keep this diagnostic and the option-restoration behavior in one override.
            TournamentDiagnostics.record("ENGINE", "uci_handshake_initialized", diagnosticContext +
                    " elapsedMs=" + ((System.nanoTime() - engineStartNs) / 1_000_000L));
            // UCI option discovery clears pending options, so re-apply the saved per-engine
            // settings (with tournament defaults only for options the user has not changed).
            TournamentManager.Engine engine = white ? whiteEngine : blackEngine;
            if (engine == null) return;
            ConcurrentMap<String, String> options = tournamentUciOptionValues.computeIfAbsent(
                    engine.id, ignored -> new ConcurrentHashMap<>());
            options.putIfAbsent("Threads", "1");
            options.putIfAbsent("Hash", "16");
            options.putIfAbsent("Ponder", "false");
            // Snapshot without taking TournamentRunner.this while the engine monitor
            // is held. This removes the Runner <-> DroidComputerPlayer lock inversion
            // observed in the freeze log.
            Map<String, String> optionSnapshot = new HashMap<>(options);
            (white ? whitePlayer : blackPlayer).setEngineUCIOptions(optionSnapshot);
        }
    }

    private static final class EmptyPgnReceiver implements PgnToken.PgnTokenReceiver {
        @Override public boolean isUpToDate() { return true; }
        @Override public void clear() { }
        @Override public void processToken(GameTree.Node node, int type, String token) { }
        @Override public void setCurrent(GameTree.Node node) { }
    }
}
