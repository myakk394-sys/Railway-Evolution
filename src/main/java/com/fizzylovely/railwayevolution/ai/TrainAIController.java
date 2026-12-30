package com.fizzylovely.railwayevolution.ai;

import com.fizzylovely.railwayevolution.CreateRailwayMod;
import com.fizzylovely.railwayevolution.ai.adapter.EcosystemRegistry;
import com.fizzylovely.railwayevolution.ai.core.ObstacleProfile;
import com.fizzylovely.railwayevolution.ai.core.SafetyManager;
import com.fizzylovely.railwayevolution.ai.core.TrainControlContext;
import com.fizzylovely.railwayevolution.ai.perception.PerceptionEngine;
import com.fizzylovely.railwayevolution.ai.state.TrainControlStateMachine;
import com.fizzylovely.railwayevolution.ai.state.TrainStateId;
import com.fizzylovely.railwayevolution.config.RailwayConfig;
import com.fizzylovely.railwayevolution.item.ModItems;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

// Train AI Controller - the "brain" of a single train.
public class TrainAIController {

    private static final ConcurrentHashMap<String, ConcurrentHashMap<String, Field>> FIELD_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ConcurrentHashMap<String, Method>> METHOD_CACHE = new ConcurrentHashMap<>();

    private final UUID trainId;
    final String shortId;
    private final double[] nodeCoordBuf = new double[3];
    private TrainState currentState;
    private TrainState previousState;
    private long stateEnteredTick;
    private long totalWaitTicks;
    private boolean isEmergency;

// Convoy / Following mode
    private UUID convoyLeaderId = null; // UUID of the train we are following
    private double convoyTargetSpeed = 0; // matched speed (m/t)
    private int convoyFollowTicks = 0; // ticks continuously in following mode
    private static final int CONVOY_CONFIRM_TICKS = 20; // ticks before entering FOLLOWING
    private static final double CONVOY_SPEED_MATCH = 0.05; // speed delta threshold (m/t)
    private static final double CONVOY_MIN_GAP = 12.0; // min safe gap to follow at (blocks)
    private static final double CONVOY_MAX_GAP = 40.0; // max gap to still follow (blocks)

// Kinematic braking
    private static final double DECEL_RATE = 0.0375; // blocks/tick² — Create's default (trainAcceleration=15/400)
    private static final double DECEL_RATE_EMERG = 0.12; // emergency hard-stop deceleration

// Predictive TTC (Time To Collision)
    private static final int CRITICAL_TTC_TICKS = 30; // < 1.5 s TTC → hard stop

// WFC distance history for exit hysteresis
    private final double[] wfcDistHistory = { -1, -1, -1 };
    private int wfcDistIdx = 0;

    // Cached environment data
    private BlockPos currentPosition;
    private Vec3 precisePosition;
    private double currentSpeed;
    private double maxSpeed;
    private boolean direction;
    private int trainLength;      // total length in blocks (edge-to-edge)
    private int carriageCount;
    private double distToDestination;
    @SuppressWarnings("unused")
    private boolean derailed;

// Create API integration fields
    private double maxSpeedWatermark = 1.4;    // Create default: trainTopSpeed=28 → 28/20=1.4 b/t
    private boolean createWaitingForSignal;     // Navigation.waitingForSignal != null
    private double createDistToSignal;          // Navigation.distanceToSignal
    private double createAcceleration = 0.0375; // Create default: trainAcceleration=15 → 15/400
    private double[] createStress;              // Train.stress[] — carriage coupling stress
    private boolean createBlocked;              // TravellingPoint.blocked — end of track
    private double createThrottle = 1.0;        // Train.throttle (0..1)

    // Bypass tracking
    @SuppressWarnings("unused")
    private boolean onOppositeTrack;
    @SuppressWarnings("unused")
    private BlockPos obstaclePosition;
    private UUID obstacleTrainId;

    // Direction tracking (for the directional forward scan "invisible
    private BlockPos previousPosition;
    private Vec3 previousPrecisePosition;
    double headingX; // normalized unit vector (package-visible for visualizer)
    double headingZ;
    private boolean headingFromMovement; // true if heading was computed from actual movement

    // Bypass mode - when bypassing/reversing, completely ignore the train
    private UUID bypassingTrainId;
    private long bypassModeUntilTick;
    private static final int BYPASS_MODE_TICKS = 300; // 15 seconds of ignore mode

    // WFC safety: when entering WAIT_FOR_CLEARANCE, lock the triggering
    private UUID wfcObstacleTrainId = null;
    private static final double BEAM_LATERAL_TOLERANCE = 1.5; // straight track beam

// Junction entry blocking
    private boolean junctionEntryBlocked = false;  // true while stopped at junction approach
    private long    junctionEntryBlockedSince = -1; // tick when we first stopped for junction

// Junction Yield Invisibility
    private UUID junctionYieldingToId = null;
    private long junctionYieldingSince = -1;
    private static final double BEAM_LATERAL_TOLERANCE_CURVE = 3.5; // curve / turn beam — wider to catch trains around bends
    // (: was 1.0 which was TIGHTER than straight - completely wrong!

// Priority / Pass-Signal system
    private int  consecutiveYields = 0;   // trains yielded to consecutively
    private long yieldSessionStart = -1;  // tick when current yield session started
    private static final int  STARVATION_THRESHOLD    = 4;    // yield to 4 trains → earn token
    private static final long PRIORITY_DURATION_TICKS = 200L; // 10 s of right-of-way

// Curve-exit lane merge
    private boolean wasOnCurvedEdge = false; // edge type from last tick
    private long    curveExitTick   = -1;    // when we exited the curve
    private static final int    CURVE_MERGE_TICKS        = 50;  // 2.5 s merge window
    private static final double CURVE_MERGE_SPEED_FACTOR = 0.70; // : raised from 0.55 — Create already slows via maxTurnSpeed()

    // Dynamic beam tolerance - updated every tick based on current edge type
    private double currentBeamTolerance = BEAM_LATERAL_TOLERANCE;

    // Avoidance marker - after reversing from a jam, remember the blocked
    private Object blockedEdge; // myLeadingEdge at the moment we started reversing
    private UUID blockedByTrainId; // obstacle train at reversal start
    private long avoidanceUntilTick; // ticks until avoidance marker expires
    private static final int AVOIDANCE_TICKS = 250; // ~12 seconds

    // Smart Junction re-routing - after being stuck for REROUTE_WAIT_TICKS
    private long junctionBlockedSinceTick = -1; // tick when we entered blocked-waiting state
    private long lastRerouteTick = -1; // last tick we triggered a reroute
    private static final int REROUTE_WAIT_TICKS = 40; // 2 s before attempting reroute
    private static final int REROUTE_COOLDOWN_TICKS = 200; // 10 s minimum between reroutes

    // Proactive detour backoff () - prevents nav-cancel spam when the
    private long proactiveDetourTick = -1;
    private int proactiveDetourRetries = 0;
    private BlockPos proactiveDetourPos = null;

    // Stuck-CRUISING backoff () - same exponential cooldown when Create
    private int stuckCruisingRetries = 0;
    private BlockPos lastStuckCruisingPos = null;

    // Stuck CRUISING recovery - if speed≈0 in CRUISING with active
    private static final int STUCK_CRUISING_REROUTE_TICKS = 120; // 6 s

    // Cached TrackGraph data for same-track detection
    private Set<UUID> myOccupiedSignalGroups = new HashSet<>();
    private Object myLeadingEdge; // TravellingPoint.edge of first carriage leading point
    private Object myTrailingEdge; // TravellingPoint.edge of last carriage trailing point
    private Object myGraph; // Train.graph

    // Reverse-escape maneuver state
    private BlockPos reversingStartPosition;
    private long reversingStartTick;
    private boolean spaceAvailableBehind;

    // Player control detection
    private boolean playerControlled;

// Junction Ghost Pass
    private final java.util.concurrent.ConcurrentHashMap<UUID, Long> junctionGhostPassMap
            = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long GHOST_PASS_TICKS = 60L; // 3 seconds


// Control-panel flags (toggled via F10 GUI)
    private boolean chatSilenced = false; // suppress in-chat state messages
    private boolean aiEnabled = true; // false = skip all AI logic, restore throttle
    private long collisionAtTick = -1; // last tick we entered buffer_critical zone
    private String trainDisplayName = ""; // read from Create's Train.name if available

// Player safety system ()
    private long playerWhistleStartTick = -1; // tick when whistle warning started
    private UUID warningPlayerUUID = null; // player currently being warned
    private boolean hasWhistleBlock = false; // cached: does this train have a whistle/horn/bell?
    private boolean whistleCached = false; // has whistle detection been run?
    private long whistleCacheExpireTick = 0; // re-scan whistle every 5 seconds

    // Create Mod train reference
    private Object createTrainRef;

    // Level reference for broadcasting chat messages
    private ServerLevel lastKnownLevel;

    // Cached reflection fields (avoid repeated lookups)
    private Field speedField;
    private Field targetSpeedField;
    private Field throttleField;
    private Field carriagesField;
    private Field navigationField;
    private Field derailedField;
    private Field manualTickField;
    private Field runtimeField;
    private Field graphField;
    private Field occupiedSignalBlocksField;
    private java.lang.reflect.Method isTurnMethod; // TrackEdge.isTurn()
    private java.lang.reflect.Method accelerationMethod; // Train.acceleration() → double
    private Field stressField;          // Train.stress (double[])
    private Field navWaitingForSignalField; // Navigation.waitingForSignal
    private Field navDistToSignalField;    // Navigation.distanceToSignal
    private boolean reflectionInitialized;

    private Field edgeTurnField; // TrackEdge.turn (BezierConnection)
    private java.lang.reflect.Method bezierGetPositionMethod; // BezierConnection.getPosition(float)
    private final ConcurrentHashMap<UUID, Long> junctionDisputeIgnoreMap = new ConcurrentHashMap<>();

    // Graph-walk scanner: TravellingPoint data for leading carriage
    private Object myLeadingNode1; // TravellingPoint.node1 (TrackNode)
    private Object myLeadingNode2; // TravellingPoint.node2 (forward direction)
    // Last-known edge/node data - persists when Create clears
    private Object myLastLeadingEdge;
    private Object myLastLeadingNode1;
    private Object myLastLeadingNode2;
    private double myLastLeadingEdgePos;
    private double myLeadingEdgePos; // TravellingPoint.position on leading edge
// Pre-computed reverse edge (edge from myLeadingNode2 ->
    Object myReverseLeadingEdge;
    private double graphDistanceToObstacle = -1; // graph distance (blocks), -1 = n/a
    private boolean graphScanActive; // true if last detection was via graph walk

    // Cached reflection for graph-walk scanner (lazily initialized)
    private Field tpNode1Field;
    private Field tpNode2Field;
    private Field tpPositionField;
    private Method getLengthMethod; // TrackEdge.getLength()
    private Method getConnectionsFromMethod; // TrackGraph.getConnectionsFrom(TrackNode)
    private Method nodeGetLocationMethod; // TrackNode.getLocation() → TrackNodeLocation (extends BlockPos)
    private Method getTotalLengthMethod; // Train.getTotalLength() → int

    // Route-aware BFS scanner: node-level next-hop map for SIDE_TRACK
    
    // Navigation.currentPath = List<Couple<TrackNode>> (confirmed via
    
    // routeNextHop maps: nodeA -> nodeB (identity-based)
    private final IdentityHashMap<Object, Object> routeNextHop = new IdentityHashMap<>();
    private Field navCurrentPathField = null;
    private boolean navPathReflInit = false;

    // Per-scan classification flags (set by graphWalkScan, consumed by
    private boolean graphHitIsParkingZone = false; // hit train is at a dead-end (depot/station)
    private boolean graphHitIsDeparting = false; // hit train is ahead, same direction, faster
    private boolean graphHitIsHeadOn = false; // hit train is head-on (oncoming via reverseEdgeMap or converging at
                                              // junction)
    private boolean graphFoundFreeDetour = false;
    // True when this train is heading AGAINST the edge's natural
    private boolean isWrongWay = false;
    // Set when BFS found a junction ahead (≥3 connections) whose exit side
    private boolean graphJunctionNotEnoughSpace = false;
// UUID of the train that triggered graphJunctionNotEnoughSpace
    private UUID graphJunctionYieldToId = null;
    // Key of the junction this train currently has reserved ().
    private long lastReservedJunctionKey = -1;
    // Set to true when graphWalkScan fully executed (had valid graph data),
    boolean graphScanRan = false;

// Adaptive track-size scaling ()
    private double localTrackCapacity = 100.0; // blocks, default = assume large
    private double bufferScale = 1.0;         // 0.3 .. 1.0


    private final TrainControlStateMachine fsmV2 = new TrainControlStateMachine();
    private final TrainControlContext ctxV2 = new TrainControlContext();
    private final PerceptionEngine perceptionV2 = new PerceptionEngine();
    private ObstacleProfile cachedObstacleProfile;

    // True when the new FSM is in FLOW_FOLLOWER state.
    private boolean InFlowFollower = false;

    // Cached speed target from FLOW_FOLLOWER - applied to override old
    private double FlowTargetSpeed = 0;

    // Last tick the new ecosystem scan ran (staggered every 3 ticks).
    private long LastEcoScanTick = -1;

    public TrainAIController(UUID trainId) {
        this.trainId = trainId;
        this.shortId = trainId.toString().substring(0, 8);
        this.currentState = TrainState.CRUISING;
        this.previousState = TrainState.CRUISING;
        this.stateEnteredTick = 0;
        this.totalWaitTicks = 0;
        this.isEmergency = false;
        this.onOppositeTrack = false;
        this.reflectionInitialized = false;
// new FSM starts in CRUISING automatically (default constructor)
    }

    public void bindCreateTrain(Object createTrain) {
        // Only reinitialize reflection if the train object actually changed
        if (this.createTrainRef != createTrain) {
            this.createTrainRef = createTrain;
            this.reflectionInitialized = false;
        }
        if (!reflectionInitialized) {
            initReflection();
        }
        // World load / train attachment: ensure throttle is restored so the
        if (this.currentState == TrainState.CRUISING && !this.playerControlled) {
            restoreThrottle();
            wakeCreateNavigation();
        }
    }

    // Cache reflection Field objects once so we don't do lookups every tick.
    private void initReflection() {
        if (reflectionInitialized || createTrainRef == null)
            return;
        try {
            Class<?> cls = createTrainRef.getClass();
            speedField = findField(cls, "speed");
            targetSpeedField = findField(cls, "targetSpeed");
            throttleField = findField(cls, "throttle");
            carriagesField = findField(cls, "carriages");
            navigationField = findField(cls, "navigation");
            derailedField = findField(cls, "derailed");
            // Create 6.0.10: try multiple field names for player control detection
            manualTickField = findField(cls, "manualTick");
            if (manualTickField == null) manualTickField = findField(cls, "manualSteer");
            if (manualTickField == null) manualTickField = findField(cls, "controlInput");
            if (manualTickField == null) manualTickField = findField(cls, "handbrake");
            runtimeField = findField(cls, "runtime");
            graphField = findField(cls, "graph");
            occupiedSignalBlocksField = findField(cls, "occupiedSignalBlocks");
            stressField = findField(cls, "stress");

            // Train.acceleration() method - returns actual decel/accel rate from
            try {
                accelerationMethod = cls.getMethod("acceleration");
                accelerationMethod.setAccessible(true);
            } catch (NoSuchMethodException e) {
                CreateRailwayMod.aiDebug("[AI] Train.acceleration() not found, using default");
            }

            reflectionInitialized = true;
        } catch (Exception e) {
            CreateRailwayMod.LOGGER.error("[AI] Reflection init failed for train {}",
                    shortId, e);
        }
    }

    // Resolve TrackEdge.isTurn() method lazily from the first available
    private void initIsTurnMethod(Object edgeObject) {
        if (isTurnMethod != null || edgeObject == null)
            return;
        try {
            isTurnMethod = edgeObject.getClass().getMethod("isTurn");
            isTurnMethod.setAccessible(true);
        } catch (NoSuchMethodException e) {
            CreateRailwayMod.LOGGER.error("[AI] TrackEdge.isTurn() lookup failed for train {}",
                    shortId, e);
        }
    }

    // Main tick - called every server tick by TrainAIManager.
    public void tick(ServerLevel level, long currentTick) {
        if (createTrainRef == null)
            return;
        this.lastKnownLevel = level;

        // Read all train data from Create Mod
        updateTrainData(level);

// Ecosystem tick (FLOW_FOLLOWER + player emergency brake)
        tickEcosystemV2(level, currentTick);

// Create API guards - don't fight Create's own systems

        // If Create is waiting for a RED SIGNAL, don't interfere.
        if (createWaitingForSignal && !playerControlled && aiEnabled) {
            // Only suppress if signal is reasonably close (< 30 blocks)
            if (createDistToSignal < 30.0) {
                // Let Create handle signal braking. Don't scan or override speed.
                updateRegistries(currentTick);
                return;
            }
        }

        // If Create says we're blocked (end of track), stop forward movement.
        if (createBlocked && !playerControlled && aiEnabled && direction && currentSpeed > 0.05) {
            if (currentState == TrainState.CRUISING) {
                forceStop();
                transitionTo(TrainState.WAIT_FOR_CLEARANCE, currentTick, "create_blocked_eot");
            }
            updateRegistries(currentTick);
            return;
        }

        // High stress -> preventive slowdown before derail at stress>4.
        if (createStress != null && !playerControlled && aiEnabled && currentSpeed > 0.3) {
            double maxStress = 0;
            for (double s : createStress) maxStress = Math.max(maxStress, s);
            if (maxStress > 2.5) {
                // Slow down to 30% speed to reduce strain
                double safeSpeed = maxSpeed * 0.3;
                if (currentSpeed > safeSpeed) {
                    applySpeedControl(safeSpeed);
                    CreateRailwayMod.aiDebug("[AI] Train {} HIGH STRESS {}, slowing to {}b/t",
                            shortId,
                            String.format("%.1f", maxStress),
                            String.format("%.2f", safeSpeed));
                }
            }
        }

// PER-TICK STOP ENFORCEMENT
        if (!playerControlled && aiEnabled
                && (currentState == TrainState.WAIT_FOR_CLEARANCE
                    || currentState == TrainState.TRAFFIC_JAM)) {
            forceStop();
            // Don't return - still need to re-evaluate if obstacle is gone

// WFC / JAM auto-timeout (400 ticks = 20 seconds)
            long timeInState = currentTick - stateEnteredTick;
            if (timeInState > 400) {
                forceRelease(currentTick, "wfc_timeout_30s");
                return;
            }
        }

        // Reset stuck-state backoff counters whenever the train is visibly
        if (currentSpeed > 0.1) {
            stuckCruisingRetries = 0;
            lastStuckCruisingPos = null;
            proactiveDetourRetries = 0;
            proactiveDetourPos = null;
        }

        // If a player is manually controlling this train, skip ALL AI logic.
        if (playerControlled || !aiEnabled) {
            if (currentState != TrainState.CRUISING) {
                // Fully release any AI stop state so the player gets immediate control.
                Arrays.fill(wfcDistHistory, -1);
                wfcDistIdx = 0;
                wfcObstacleTrainId = null;
                totalWaitTicks = 0;
                junctionBlockedSinceTick = -1;
                junctionEntryBlocked = false;
                junctionYieldingToId = null;
                junctionYieldingSince = -1;
                obstacleTrainId = null;
                // Restore throttle ONCE so the player has full control immediately.
                restoreThrottle();
                // Do NOT call wakeCreateNavigation() when player is in control!
                if (!playerControlled) {
                    wakeCreateNavigation();
                }
                transitionTo(TrainState.CRUISING, currentTick, playerControlled ? "player_control" : "ai_disabled");
            }
// Player trains MUST stamp VBS so other AI trains detect them!
            proactiveReserve(currentTick);
            updateRegistries(currentTick);
            return;
        }

        // Stamp VBS footprint so other trains can see us in segment-conflict
        proactiveReserve(currentTick);

        // Player safety system - detect players on tracks ahead ()
        if (RailwayConfig.safeModeEnabled) {
            ServerPlayer playerOnTrack = scanForPlayerOnTrack(level);
            if (playerOnTrack != null) {
                double playerDist = distanceToPlayer(playerOnTrack);
                handlePlayerOnTrack(playerOnTrack, playerDist, currentTick);
                return; // Player safety overrides all other AI logic this tick
            } else if (warningPlayerUUID != null) {
                // Player moved away - reset warning state
                playerWhistleStartTick = -1;
                warningPlayerUUID = null;
            }
        }

        // Auto-clear bypass mode early if the bypassed train is now behind us
        clearBypassIfPassed();

        // Initialize graph-walk reflection for obstacle scanning
        initGraphWalkReflection();

// Auto-expire junction yield invisibility (15s max, or when the other
        if (junctionYieldingToId != null && junctionYieldingSince >= 0) {
            boolean shouldExpire = (currentTick - junctionYieldingSince) > 300;
            if (!shouldExpire) {
                TrainAIManager yMgr = TrainAIManager.getInstance();
                if (yMgr != null) {
                    TrainAIController yWinner = yMgr.getController(junctionYieldingToId);
                    if (yWinner == null || rawDistanceBetween(this, yWinner) > 30.0) {
                        shouldExpire = true;
                    }
                }
            }
            if (shouldExpire) {
                CreateRailwayMod.aiDebug("[AI] Train {} yield-invis expired for {}",
                        shortId,
                        junctionYieldingToId.toString().substring(0, 8));
                junctionYieldingToId = null;
                junctionYieldingSince = -1;
            }
        }

        // Ghost-pass cleanup: remove expired entries each tick
        if (!junctionGhostPassMap.isEmpty()) {
            final long nowTick = currentTick;
            junctionGhostPassMap.entrySet().removeIf(e -> nowTick > e.getValue());
        }

        TrainAIController obstacleController = scanForObstacleController(level);
        boolean obstacleDetected = obstacleController != null;

        // Ghost-pass override (CORRECT direction)
        if (obstacleDetected && obstacleController != null && isIgnoringDisputedTrain(obstacleController)) {
            CreateRailwayMod.aiDebug(
                    "[Junction] {} completely ignoring disputed/yielding train {}",
                    shortId,
                    obstacleController.shortId);
            obstacleController = null;
            obstacleDetected = false;
        }
        // Junction proximity post-scan was REMOVED here.

        // Physical proximity scan: last-resort collision guard. Runs every tick.
        if (currentPosition != null && currentSpeed > 0.02 && headingFromMovement) {
            TrainAIManager emMgr = TrainAIManager.getInstance();
            if (emMgr != null) {
                double emergencyRange = 20.0;
                // Omni zone: tight range, catches junction cross-traffic
                double junctionOmniRange = 5.0;
                double closestEmDist = emergencyRange + 1;
                TrainAIController closestEmHit = null;
                for (TrainAIController other : emMgr.getAllControllers()) {
                    if (isIgnoringDisputedTrain(other)) continue;
                    if (other.currentPosition == null) continue;
                    // A physical fallback must never bridge independent TrackGraphs.
                    if (myGraph != null && other.myGraph != null && myGraph != other.myGraph) continue;
                    // Y filter \u2014 generous for slopes
                    int dy = Math.abs(currentPosition.getY() - other.currentPosition.getY());
                    if (dy > 6) continue;

                    double dx = other.currentPosition.getX() - currentPosition.getX();
                    double dz = other.currentPosition.getZ() - currentPosition.getZ();
                    double dist = Math.sqrt(dx * dx + dz * dz);
                    if (dist > emergencyRange || dist < 0.5) continue;

                    double invDist = 1.0 / dist;
                    double dirX = dx * invDist;
                    double dirZ = dz * invDist;
                    double dot = dirX * headingX + dirZ * headingZ;

                    if (dist <= junctionOmniRange) {
                        // Ultra-close omni zone \u2014 catches junction cross-traffic
                        if (dot < -0.5) continue;
                        // when graph data available, skip confirmed parallel-track trains
                        if (hasSufficientTrackData() && other.hasSufficientTrackData()) {
                            if (!isOnSameTrack(other)) continue;
                        } else {
                            // No graph data: use tight perpDist filter (3 blocks)
                            double perpDist = Math.abs(dx * headingZ - dz * headingX);
                            if (perpDist > 3.0) continue;
                        }
                        if (dist < closestEmDist) {
                            closestEmDist = dist;
                            closestEmHit = other;
                        }
                        continue; // handled, skip cone check below
                    }

                    // if BFS ran and found no obstacle, skip physical scan
                    if (graphScanRan && obstacleController == null) continue;

                    // Beyond omni zone: directional cone
                    if (dot < 0.3) continue; // behind us or far to side

                    // lateral tolerance reduced 8\u21924 blocks.
                    double lateral = Math.abs(dx * headingZ - dz * headingX);
                    if (lateral > 3.5) continue;

                    // Extra filter: when graph data available, skip parallel-track trains
                    if (hasSufficientTrackData() && other.hasSufficientTrackData()) {
                        if (!isOnSameTrack(other)) continue;
                    }

                    if (dist < closestEmDist) {
                        closestEmDist = dist;
                        closestEmHit = other;
                    }
                }
                if (closestEmHit != null) {
                    // Ghost-pass check: skip yielder
                    boolean yieldsToUs = closestEmHit.junctionYieldingToId != null
                            && closestEmHit.junctionYieldingToId.equals(this.trainId);
                    if (yieldsToUs) {
                        CreateRailwayMod.aiDebug(
                                "[Junction] {} phys-skip {} (they yield to us)",
                                shortId,
                                closestEmHit.shortId);
                    } else {
                        // Override BFS only if physical scan found something SIGNIFICANTLY
                        double bfsDist = (obstacleController != null && graphDistanceToObstacle > 0)
                                ? graphDistanceToObstacle : Double.MAX_VALUE;
                        if (closestEmDist < bfsDist - 4.0 || bfsDist == Double.MAX_VALUE) {
                            obstacleController = closestEmHit;
                            obstacleDetected = true;
                            graphDistanceToObstacle = closestEmDist;
                            CreateRailwayMod.aiDebug(
                                    "[AI] Train {} PHYS-DETECT {} at {}b (spd={}, player={}, omni={})",
                                    shortId,
                                    closestEmHit.shortId,
                                    (int) closestEmDist,
                                    String.format("%.2f", closestEmHit.currentSpeed),
                                    closestEmHit.playerControlled,
                                    closestEmDist <= junctionOmniRange);
                        }
                    }
                }

            }
        }

// Emergency pre-stop: physical distance safety
        if (obstacleController != null && currentPosition != null
                && obstacleController.currentPosition != null) {
            double quickDist = distanceBetween(this, obstacleController);

            boolean obsYieldsToUs = isIgnoringDisputedTrain(obstacleController);
            boolean safeToPassObstacle = obsYieldsToUs || (lastReservedJunctionKey != -1 && !graphHitIsHeadOn);

            if (!safeToPassObstacle) {
                if (quickDist <= 4.0) {
                    // IMMEDIATE: overlap or near-overlap -> hard stop
                    forceStop();
                } else if (quickDist <= BUFFER_CRITICAL * bufferScale) {
                    // CRITICAL zone -> hard stop
                    forceStop();
                } else if (quickDist <= 12.0 && currentSpeed > 0.5) {
                    // CAUTION zone -> limit to 40% max speed
                    double cautionSpeed = maxSpeed * 0.4;
                    if (currentSpeed > cautionSpeed) {
                        applySpeedControl(cautionSpeed);
                    }
                }
            }
// Anti-overlap enforcement ()
            if (quickDist < 0) {
                forceStop();
                if (currentState != TrainState.WAIT_FOR_CLEARANCE) {
                    transitionTo(TrainState.WAIT_FOR_CLEARANCE, currentTick,
                            "anti_overlap_gap=" + String.format("%.1f", quickDist));
                    CreateRailwayMod.aiWarn(
                            "[AI] Train {} OVERLAP detected (gap={}b) with {} — emergency lockout",
                            shortId,
                            String.format("%.1f", quickDist),
                            obstacleController.shortId);
                }
// Overlap deadlock breaker ()
                if (currentState == TrainState.WAIT_FOR_CLEARANCE
                        && (currentTick - stateEnteredTick) > 60
                        && RailwayConfig.reverseManeuverEnabled.get()) {
                    int myHash = trainId.hashCode();
                    int oppHash = obstacleController.trainId.hashCode();
                    boolean isJunior = (myHash != oppHash)
                            ? myHash < oppHash
                            : trainId.compareTo(obstacleController.trainId) < 0;
                    if (isJunior) {
                        CreateRailwayMod.aiWarn(
                                "[AI] Train {} OVERLAP DEADLOCK — junior reversing to separate from {}",
                                shortId,
                                obstacleController.shortId);
                        reversingStartPosition = currentPosition;
                        reversingStartTick = currentTick;
                        blockedEdge = myLeadingEdge;
                        blockedByTrainId = obstacleController.trainId;
                        avoidanceUntilTick = currentTick + AVOIDANCE_TICKS;
                        transitionTo(TrainState.REVERSING, currentTick, "overlap_deadlock_reverse");
                        obstaclePosition = null;
                        obstacleTrainId = null;
                        totalWaitTicks = 0;
                    }
                }
            }
        }

        // Scan behind for reverse-path safety
        TrainAIController behindTrain = scanBehindForObstacle();
        spaceAvailableBehind = (behindTrain == null);
        // Topology failsafe: if another train's head node is our tail node,
        
        // JUNCTION GUARD: At junctions multiple branches share the same node
        if (spaceAvailableBehind && myLeadingNode1 != null) {
            TrainAIManager nodeMgr = TrainAIManager.getInstance();
            if (nodeMgr != null) {
                for (TrainAIController other : nodeMgr.getAllControllers()) {
                    if (other.trainId.equals(this.trainId))
                        continue;
                    if (bypassingTrainId != null && other.trainId.equals(bypassingTrainId))
                        continue;
                    // Same "yielding-to-us" exception as in scanBehindForObstacle
                    if ((other.currentState == TrainState.YIELDING
                            || other.currentState == TrainState.WAIT_FOR_CLEARANCE
                            || other.currentState == TrainState.TRAFFIC_JAM)
                            && trainId.equals(other.obstacleTrainId))
                        continue;
                    if (other.myLeadingNode2 != myLeadingNode1)
                        continue;
                    // Junction convergence guard
                    boolean differentEdge = myLeadingEdge != null && other.myLeadingEdge != null
                            && myLeadingEdge != other.myLeadingEdge
                            && myTrailingEdge != other.myLeadingEdge; // not directly connected behind us
                    boolean actuallyBehind = !differentEdge && isOnSameTrack(other);
                    if (!actuallyBehind && other.currentPosition != null && currentPosition != null) {
                        double tox = other.currentPosition.getX() - currentPosition.getX();
                        double toz = other.currentPosition.getZ() - currentPosition.getZ();
                        double dot = tox * headingX + toz * headingZ;
                        // Use strict threshold for different-edge (convergence) case to avoid
                        double threshold = differentEdge ? -0.5 : -0.1;
                        actuallyBehind = (dot < threshold);
                    }
                    if (actuallyBehind) {
                        spaceAvailableBehind = false;
                        break;
                    }
                }
            }
        }

        // Distance to forward obstacle (needed for sandwiched check)
        double forwardDist = Double.MAX_VALUE;
        if (obstacleDetected) {
            if (graphScanActive && graphDistanceToObstacle > 0) {
                forwardDist = graphDistanceToObstacle;
            } else {
                forwardDist = distanceBetween(this, obstacleController);
            }
        }

        // SANDWICHED = train close ahead (<= 15 blocks) AND train behind.
        
        // Exception: if the obstacle ahead is already REVERSING (actively
        boolean obstacleAlreadyReversing = obstacleController != null
                && obstacleController.currentState == TrainState.REVERSING;
        boolean sandwiched = obstacleDetected && !spaceAvailableBehind && forwardDist <= 15.0
                && !obstacleAlreadyReversing;

        // State-specific decision
        if (currentState == TrainState.REVERSING) {
            // Dedicated reverse handler - uses its own heading-based scan for
            handleReversing(currentTick);
        } else if (!obstacleDetected && graphJunctionNotEnoughSpace
                && currentState != TrainState.WAIT_FOR_CLEARANCE
                && currentState != TrainState.TRAFFIC_JAM) {
// Junction look-ahead
            double juncDist = graphDistanceToObstacle > 0 ? graphDistanceToObstacle : 10;

            com.fizzylovely.railwayevolution.ai.priority.TrainPriorityRegistry juncReg =
                    com.fizzylovely.railwayevolution.ai.priority.TrainPriorityRegistry.getInstance();
            int myJuncPriVal = juncReg.getEffectivePriority(this.trainId).value;

            if (myJuncPriVal >= 3) {
                // Priority 3+ trains don't yield at junctions - lower trains clear the
            } else {
                // Normal priority - kinematic stop before the junction, then yield
                if (currentSpeed < 0.05 || juncDist < 3) {
                    forceStop();
                } else {
                    double stopDist = Math.max(2.0, juncDist - 3.0);
                    double decel = getDecelRate();
                    double vTarget = Math.sqrt(Math.max(0, 2.0 * decel * stopDist));
                    vTarget = Math.min(vTarget, maxSpeed * 0.5);
                    if (vTarget < currentSpeed) applySpeedControl(vTarget);
                }
                junctionEntryBlocked = true;
                if (junctionEntryBlockedSince < 0) junctionEntryBlockedSince = currentTick;
                if (graphJunctionYieldToId != null) {
                    junctionYieldingToId = graphJunctionYieldToId;
                    if (junctionYieldingSince < 0) junctionYieldingSince = currentTick;
                }
                transitionTo(TrainState.YIELDING, currentTick, "junction_entry_blocked");
            }
        } else if (sandwiched) {
            // TRAFFIC JAM - train in front AND behind, just wait
            forceStop();
            transitionTo(TrainState.TRAFFIC_JAM, currentTick,
                    "jam_front_and_behind");
        } else if (obstacleDetected) {
            double dist = distanceBetween(this, obstacleController);
// Use the SMALLER of physical and graph distance (most conservative).
            if (graphScanActive && graphDistanceToObstacle > 0) {
                dist = Math.min(dist, graphDistanceToObstacle);
            }

// Priority check: numeric level first, starvation tokens as tiebreaker
            TrainAIManager prChkMgr = TrainAIManager.getInstance();

            com.fizzylovely.railwayevolution.ai.priority.TrainPriorityRegistry numReg =
                    com.fizzylovely.railwayevolution.ai.priority.TrainPriorityRegistry.getInstance();
            com.fizzylovely.railwayevolution.ai.priority.TrainPriorityLevel myPri =
                    numReg.getEffectivePriority(this.trainId);
            com.fizzylovely.railwayevolution.ai.priority.TrainPriorityLevel obsPri =
                    numReg.getEffectivePriority(obstacleController.trainId);

            boolean weWin  = myPri.dominates(obsPri);
            boolean obsWin = obsPri.dominates(myPri);
            boolean equal  = myPri.equalPriorityTo(obsPri);
            int delta = myPri.value - obsPri.value;

            // Starvation tokens only apply between equal-priority trains
            boolean obsHasToken = prChkMgr != null && equal && prChkMgr.hasPriority(obstacleController.trainId, currentTick);
            boolean weHaveToken = prChkMgr != null && equal && prChkMgr.hasPriority(this.trainId, currentTick);

            // On a straight single track, priority doesn't help - can't pass
            boolean atJunction = graphJunctionNotEnoughSpace || graphHitIsHeadOn
                    || lastReservedJunctionKey != -1;
            boolean tailgating = !atJunction && obstacleController.direction == this.direction && !graphHitIsDeparting;

            boolean junctionWeHold = (lastReservedJunctionKey != -1);
            boolean obsYieldsToUs = (obstacleController.junctionYieldingToId != null
                    && obstacleController.junctionYieldingToId.equals(this.trainId));
            boolean weYieldToObs = (this.junctionYieldingToId != null
                    && this.junctionYieldingToId.equals(obstacleController.trainId));
            boolean junctionWeWin = junctionWeHold || obsYieldsToUs;
            boolean junctionObsWin = weYieldToObs || (graphJunctionNotEnoughSpace && !junctionWeHold);

            boolean effectiveWin = weWin || (equal && (weHaveToken && !obsHasToken || (atJunction && junctionWeWin && !junctionObsWin)));
            boolean effectiveLoss = obsWin || (equal && (obsHasToken && !weHaveToken || (atJunction && junctionObsWin && !junctionWeWin)));

            if (effectiveWin) {
                if (tailgating) {
                    // Same track, same direction - follow normally regardless of priority
                    handleObstacleDetected(dist, obstacleController, currentTick);
                } else {
                    // We have right-of-way at this junction/crossing.
                    numReg.resetAging(this.trainId);
                    if (graphHitIsHeadOn && dist < BUFFER_CLEARANCE * bufferScale) {
                        // Head-on on the same single track: safety brake
                        graphHitIsDeparting = true;
                        handleObstacleDetected(dist, obstacleController, currentTick);
                    } else {
                        // Winner passes without stopping - restore cruising if previously
                        if (currentState != TrainState.CRUISING) {
                            restoreThrottle();
                            wakeCreateNavigation();
                            transitionTo(TrainState.CRUISING, currentTick, "priority_right_of_way");
                        } else if (throttleField != null) {
                            try {
                                if (throttleField.getDouble(createTrainRef) < 0.99) {
                                    restoreThrottle();
                                }
                            } catch (Exception ignored) {}
                        }
                    }
                }
            } else if (effectiveLoss) {
                numReg.incrementAging(this.trainId);
                if (tailgating) {
                    // Higher-priority train ahead on same track - follow it normally
                    handleObstacleDetected(dist, obstacleController, currentTick);
                } else if (currentState != TrainState.YIELDING && currentState != TrainState.WAIT_FOR_CLEARANCE) {
                    smoothStop();
                    transitionTo(TrainState.YIELDING, currentTick, "yield_to_" + obstacleController.shortId);
                    this.junctionYieldingToId = obstacleController.trainId;
                    this.junctionYieldingSince = currentTick;
                    // Invisibility: grant the winner bypass ignore so it crosses without
                    int invisTicks = Math.min(300, 100 + Math.abs(delta) * 24);
                    if (prChkMgr != null) {
                        TrainAIController hiCtrl = prChkMgr.getController(obstacleController.trainId);
                        if (hiCtrl != null) hiCtrl.setBypassIgnore(this.trainId, currentTick + invisTicks);
                    }
                } else {
                    smoothStop();
                }
            } else {
                if (currentState == TrainState.YIELDING || currentState == TrainState.WAIT_FOR_CLEARANCE) {
                    numReg.incrementAging(this.trainId);
                }
                if (currentState == TrainState.WAIT_FOR_CLEARANCE && dist < BUFFER_CLEARANCE * bufferScale) {
                    smoothStop();
                } else {
                    handleObstacleDetected(dist, obstacleController, currentTick);
                }
            }
        } else {
            handleNoObstacle(currentTick);
        }

        // Escalation logic for stuck trains
        if (currentState == TrainState.TRAFFIC_JAM) {
            totalWaitTicks++;
            forceStop();
            long maxYield = RailwayConfig.maxYieldTicks.get();

// Fast priority escalation (120 ticks = 6 s)
            if (totalWaitTicks > 120 && obstacleTrainId != null) {
                TrainAIManager mgrJ = TrainAIManager.getInstance();
                TrainAIController oppJ = mgrJ != null ? mgrJ.getController(obstacleTrainId) : null;
                if (oppJ != null && (oppJ.getCurrentState() == TrainState.TRAFFIC_JAM
                        || oppJ.getCurrentState() == TrainState.YIELDING
                        || oppJ.getCurrentState() == TrainState.WAIT_FOR_CLEARANCE)) {
                    int myHash = trainId.hashCode();
                    int oppHash = obstacleTrainId.hashCode();
                    boolean isSenior = (myHash != oppHash)
                            ? myHash > oppHash
                            : trainId.compareTo(obstacleTrainId) > 0;
                    if (isSenior) {
                        trySmartJunctionReroute(currentTick);
                    }
                }
            }

            if (totalWaitTicks > maxYield) {
                // JAM escalation - after maxYieldTicks the jam is not self-clearing.
                if (spaceAvailableBehind && RailwayConfig.reverseManeuverEnabled.get()) {
                    CreateRailwayMod.aiLog(
                            "[AI] Train {} JAM escalating to YIELDING (space behind clear after {}t)",
                            shortId, totalWaitTicks);
                    totalWaitTicks = 0;
                    transitionTo(TrainState.YIELDING, currentTick, "jam_deescalate_space_behind");
                } else if (totalWaitTicks > maxYield * 2 && RailwayConfig.reverseManeuverEnabled.get()) {
                    // Forced de-escalation: both sides still blocked after 2× maxYield.
                    CreateRailwayMod.aiLog("[AI] Train {} JAM FORCE de-escalate ({}t > maxYield*2)",
                            shortId, totalWaitTicks);
                    totalWaitTicks = 0;
                    transitionTo(TrainState.YIELDING, currentTick, "jam_force_deescalate");
                } else {
                    // Still blocked both sides - try smart reroute
                    trySmartJunctionReroute(currentTick);
                }
            }
        } else if (currentState == TrainState.WAIT_FOR_CLEARANCE) {
            // Buffer lockout - keep the train fully stopped to prevent hitbox
            totalWaitTicks++;
            forceStop();
            // Only attempt reroute after extended wait (120 ticks = 6s) to avoid
            if (totalWaitTicks > 120) {
                trySmartJunctionReroute(currentTick);
            }
        } else if (currentState == TrainState.YIELDING) {
            totalWaitTicks++;
            // Smart junction reroute: attempt before escalating to reverse.
            trySmartJunctionReroute(currentTick);
            long maxYield = RailwayConfig.maxYieldTicks.get();
            boolean reverseEnabled = RailwayConfig.reverseManeuverEnabled.get();

// Head-on fast resolution (30 ticks = 1.5 sec)
            boolean dirResolved = false;
            if (totalWaitTicks > 30 && reverseEnabled && obstacleTrainId != null && graphHitIsHeadOn) {
                TrainAIManager mgrDir = TrainAIManager.getInstance();
                TrainAIController oppDir = mgrDir != null ? mgrDir.getController(obstacleTrainId) : null;
                if (oppDir != null
                        && (oppDir.getCurrentState() == TrainState.YIELDING
                                || oppDir.getCurrentState() == TrainState.WAIT_FOR_CLEARANCE
                                || oppDir.getCurrentState() == TrainState.TRAFFIC_JAM)) {
                    int myHash = trainId.hashCode();
                    int oppHash = obstacleTrainId.hashCode();
                    boolean isSenior = (myHash != oppHash)
                            ? myHash > oppHash
                            : trainId.compareTo(obstacleTrainId) > 0;
                    dirResolved = true;
                    if (isSenior) {
                        forceStop(); // senior: hold position, junior will reverse
                    } else if (spaceAvailableBehind) {
                        // Junior: reverse to clear the head-on
                        CreateRailwayMod.aiLog(
                                "[AI] Train {} head-on reverse (junior vs {}, wait={}t)",
                                shortId,
                                obstacleTrainId.toString().substring(0, 8), totalWaitTicks);
                        reversingStartPosition = currentPosition;
                        reversingStartTick = currentTick;
                        blockedEdge = myLeadingEdge;
                        blockedByTrainId = obstacleTrainId;
                        avoidanceUntilTick = currentTick + AVOIDANCE_TICKS;
                        transitionTo(TrainState.REVERSING, currentTick, "head_on_reverse");
                        obstaclePosition = null;
                        obstacleTrainId = null;
                        totalWaitTicks = 0;
                        dirResolved = false; // state changed — don’t suppress follow-on blocks
                    } else {
                        forceStop(); // junior but no space yet — wait
                    }
                }
            }

// Fast deadlock resolution (120 ticks = 6 sec)
            if (junctionEntryBlocked) {
                if (!graphJunctionNotEnoughSpace) {
                    // Junction is now clear - reset flag and fall through to normal
                    junctionEntryBlocked = false;
                    junctionEntryBlockedSince = -1;
                    junctionYieldingToId = null;
                    junctionYieldingSince = -1;
                    // fall through: handleNoObstacle will transition to CRUISING
                } else {
                    // Still blocked: hold position, but do NOT reset the start timer
                    boolean juncTimedOut = junctionEntryBlockedSince >= 0
                            && (currentTick - junctionEntryBlockedSince) > 40;
                    if (!juncTimedOut) {
                        forceStop(); // hold position without escalating to REVERSING
                        // Try reroute every 20 ticks while junction-blocked
                        if ((currentTick - junctionEntryBlockedSince) % 20 == 0) {
                            trySmartJunctionReroute(currentTick);
                        }
                        return; // suppress REVERSING / WFC escalation below
                    } else {
                        // 3-second timeout: give up, allow normal logic to take over
                        junctionEntryBlocked = false;
                        junctionEntryBlockedSince = -1;
                        junctionYieldingToId = null;
                        junctionYieldingSince = -1;
                        CreateRailwayMod.aiLog("[AI] Train {} junction entry block timed out after 40t",
                                shortId);
                    }
                }
            }

            if (!dirResolved && totalWaitTicks > 120 && reverseEnabled && obstacleTrainId != null) {
                TrainAIManager mgrFast = TrainAIManager.getInstance();
                TrainAIController opp = mgrFast != null ? mgrFast.getController(obstacleTrainId) : null;
                boolean oppBlocking = opp != null && (opp.getCurrentState() == TrainState.YIELDING
                        || opp.getCurrentState() == TrainState.WAIT_FOR_CLEARANCE
                        || opp.getCurrentState() == TrainState.TRAFFIC_JAM
                        || (opp.getCurrentState() == TrainState.CRUISING && opp.getCurrentSpeed() < 0.02));
                if (oppBlocking) {
                    int myHash = trainId.hashCode();
                    int oppHash = obstacleTrainId.hashCode();
                    // Determine who is "senior" (waits) and who is "junior" (reverses)
                    boolean isSenior = (myHash != oppHash)
                            ? myHash > oppHash
                            : trainId.compareTo(obstacleTrainId) > 0;
                    if (isSenior) {
                        // Senior - stay stopped, let the junior clear first
                        forceStop();
                    } else if (spaceAvailableBehind) {
                        // Junior - reverse to unblock the junction
                        CreateRailwayMod.aiLog(
                                "[AI] Train {} priority-reverse (junior vs {}, wait={}t)",
                                shortId,
                                obstacleTrainId.toString().substring(0, 8), totalWaitTicks);
                        reversingStartPosition = currentPosition;
                        reversingStartTick = currentTick;
                        blockedEdge = myLeadingEdge;
                        blockedByTrainId = obstacleTrainId;
                        avoidanceUntilTick = currentTick + AVOIDANCE_TICKS;
                        transitionTo(TrainState.REVERSING, currentTick, "priority_junction_reverse");
                        obstaclePosition = null;
                        obstacleTrainId = null;
                        totalWaitTicks = 0;
                    }
                    // (junior with no space behind: fall through to maxYield path below)
                }
            }

// Standard reverse escalation (maxYieldTicks, default 300)
            
            // Before reverse, check if we have space behind.
            if (!dirResolved && totalWaitTicks > maxYield && reverseEnabled && spaceAvailableBehind) {

                // Head-on deadlock tie-breaker: when two trains face each other and BOTH
                if (graphHitIsHeadOn && obstacleTrainId != null) {
                    TrainAIManager mgrTB = TrainAIManager.getInstance();
                    TrainAIController opp = mgrTB != null ? mgrTB.getController(obstacleTrainId) : null;
                    boolean oppStillConflicting = opp != null && (opp.getCurrentState() == TrainState.YIELDING
                            || opp.getCurrentState() == TrainState.WAIT_FOR_CLEARANCE
                            || opp.getCurrentState() == TrainState.REVERSING);
                    if (oppStillConflicting && trainId.compareTo(obstacleTrainId) > 0) {
                        // We are the "higher UUID" - defer and let the other train reverse first
                        totalWaitTicks = maxYield / 2;
                        return;
                    }
                }
                reversingStartPosition = currentPosition;
                reversingStartTick = currentTick;
                // Save the blocked edge so after reverse we can immediately re-yield
                blockedEdge = myLeadingEdge;
                blockedByTrainId = obstacleTrainId;
                avoidanceUntilTick = currentTick + AVOIDANCE_TICKS;
                // transitionTo needs obstacleTrainId to activate bypass-ignore mode,
                transitionTo(TrainState.REVERSING, currentTick, "last_in_jam_reversing");
                obstaclePosition = null;
                obstacleTrainId = null;
                totalWaitTicks = 0;
            }
        } else if (currentState != TrainState.REVERSING) {
            totalWaitTicks = 0;
            // Clear junction entry block whenever we leave YIELDING normally
            if (junctionEntryBlocked) {
                junctionEntryBlocked = false;
                junctionEntryBlockedSince = -1;
                junctionYieldingToId = null;
                junctionYieldingSince = -1;
            }
        }

        // Soft-resume ramp + curve-exit merge cap.
        if (curveExitTick == Long.MAX_VALUE) {
            curveExitTick = currentTick;
        }
        applyResumeRamp(currentTick);
        // Curve-exit merge speed cap (lower priority than forceStop, but
        if (curveExitTick > 0 && curveExitTick != Long.MAX_VALUE) {
            long elapsed = currentTick - curveExitTick;
            if (elapsed < CURVE_MERGE_TICKS && currentState == TrainState.CRUISING) {
                double mergeCap = maxSpeed * CURVE_MERGE_SPEED_FACTOR;
                if (currentSpeed > mergeCap) {
                    applySpeedControl(mergeCap);
                    CreateRailwayMod.aiDebug(
                        "[AI] Train {} curve-exit merge cap {} b/t (t+{})",
                        shortId,
                        String.format("%.2f", mergeCap), elapsed);
                }
            } else if (elapsed >= CURVE_MERGE_TICKS) {
                curveExitTick = -1; // merge window expired
            }
        }
    }

    public ServerLevel getLastKnownLevel() {
        return lastKnownLevel;
    }

    private String dimensionId() {
        return lastKnownLevel != null ? lastKnownLevel.dimension().location().toString() : "minecraft:overworld";
    }


// Ecosystem tick (FLOW_FOLLOWER + emergency follow-brake)

    // Ecosystem tick - добавляет два новых поведения без конфликта со
    private void tickEcosystemV2(ServerLevel level, long currentTick) {
        // Пропускаем если AI выключен или поезд в конфликтующих состояниях
        if (!aiEnabled || playerControlled) {
            InFlowFollower = false;
            FlowTargetSpeed = 0;
            return;
        }
        // Не применяем FLOW_FOLLOWER если поезд уже в активном манёвре
        if (currentState == TrainState.REVERSING
                || currentState == TrainState.TRAFFIC_JAM) {
            InFlowFollower = false;
            FlowTargetSpeed = 0;
            return;
        }

        // Стагерированный скан - 3 фазы по hashCode (не 4!)
        int scanPhase = Math.floorMod(trainId.hashCode(), 3);
        boolean shouldScan = ((currentTick % 3) == scanPhase);

// 1. Заполнить контекст из уже прочитанных полей (0 доп. рефлексии)
        ctxV2.reset();
        ctxV2.currentTick       = currentTick;
        ctxV2.speed             = currentSpeed;
        ctxV2.maxSpeed          = maxSpeed;
        ctxV2.acceleration      = createAcceleration;
        ctxV2.playerControlled  = false;
        ctxV2.headingX          = headingX;
        ctxV2.headingZ          = headingZ;
        ctxV2.headingValid      = headingFromMovement;
        ctxV2.leadingPosition   = precisePosition;
        ctxV2.graphScanRan      = graphScanRan;
        ctxV2.spaceAvailableBehind = spaceAvailableBehind;

        // Подключить ITrainHandle (только для чтения в PerceptionEngine)
        EcosystemRegistry eco = EcosystemRegistry.getInstance();
        ctxV2.selfHandle = eco.getAiHandle(trainId);
        if (ctxV2.selfHandle == null) return;

        // Заполнить приоритет нашего поезда (используется в
        ctxV2.selfPriority = com.fizzylovely.railwayevolution.ai.priority.TrainPriorityRegistry
                .getInstance().getEffectivePriority(trainId);

// 2. PerceptionEngine скан - кэширование профиля
        if (shouldScan) {
            try {
                ObstacleProfile profile = perceptionV2.scan(
                        ctxV2.selfHandle,
                        ctxV2,
                        eco.allHandles(),
                        routeNextHop,
                        50.0 * bufferScale);
                cachedObstacleProfile = profile;  // persist until next scan
                ctxV2.obstacleProfile = profile;
                LastEcoScanTick = currentTick;
            } catch (Exception e) {
                CreateRailwayMod.LOGGER.error("[EcoV2] scan error for train {}",
                        shortId, e);
                return;
            }
        } else {
            // Non-scan tick: restore cached profile (may be null on first tick - OK)
            ctxV2.obstacleProfile = cachedObstacleProfile;
        }

        ObstacleProfile obs = ctxV2.obstacleProfile;
        if (obs == null) {
            // Нет профиля и нет кэша (первый тик) - безопасный выход
            InFlowFollower = false;
            FlowTargetSpeed = 0;
            return;
        }

// 3. FLOW_FOLLOWER
        if (obs.isFlowCandidate
                && (currentState == TrainState.CRUISING
                    || currentState == TrainState.ANALYZING_OBSTACLE
                    || currentState == TrainState.YIELDING)) {

            InFlowFollower = true;

            double leaderSpeed = obs.flowTargetSpeed;
            if (leaderSpeed < 0) leaderSpeed = 0;

            // Плавный lerp α=0.15 - не прыгаем резко
            double lerpSpeed = currentSpeed + (leaderSpeed - currentSpeed) * 0.15;
            lerpSpeed = Math.max(0, Math.min(maxSpeed, lerpSpeed));
            FlowTargetSpeed = lerpSpeed;

            // Применяем через старый метод - совместимо с throttle/targetSpeed
            applySpeedControl(lerpSpeed);

            // Если старый код перешёл в YIELDING - отпустить его,
            if (currentState == TrainState.YIELDING) {
                forceRelease(currentTick, "_flow_follower");
            }

            CreateRailwayMod.aiDebug(
                    "[EcoV2] {} FLOW {} → lerp={} (leader={}, dist={}, player={})",
                    shortId,
                    String.format("%.2f", currentSpeed),
                    String.format("%.2f", lerpSpeed),
                    String.format("%.2f", leaderSpeed),
                    String.format("%.1f", obs.distance),
                    obs.leaderIsPlayer ? "Y" : "N");

        } else {
            InFlowFollower = false;
            FlowTargetSpeed = 0;
        }

// 4. EMERGENCY_FOLLOW_BRAKE (только когда лидер резко тормозит)
        if (obs.hasObstacle() && (obs.isFlowCandidate || obs.isDeparting)) {
            SafetyManager safety = fsmV2.getSafetyManager();
            SafetyManager.SafetyResult verdict = safety.evaluate(ctxV2, currentSpeed);
            if (verdict.verdict() == SafetyManager.Verdict.EMERGENCY_FOLLOW_BRAKE) {
                double emergencySpeed = Math.max(0, verdict.maxAllowedSpeed);
                if (emergencySpeed < Math.abs(currentSpeed)) {
                    double signedEmergencySpeed = Math.copySign(emergencySpeed, currentSpeed);
                    // Применяем через старый applySpeedControl - нет конфликта
                    applySpeedControl(signedEmergencySpeed);
                    CreateRailwayMod.aiDebug(
                            "[EcoV2] {} EMERGENCY_BRAKE → {:.2f}b/t (leader decel)",
                            shortId,
                            signedEmergencySpeed);
                }
            }
        } else {
            // Лидер сменился или нет лидера - сбрасываем историю скоростей
            fsmV2.getSafetyManager().resetLeaderTracking();
        }
    }


// Data reading from Create Mod

    private void updateTrainData(ServerLevel level) {
        if (createTrainRef == null || !reflectionInitialized)
            return;

        // Save previous position for directional scanner heading computation
        if (this.currentPosition != null) {
            this.previousPosition = this.currentPosition;
        }
        if (this.precisePosition != null) {
            this.previousPrecisePosition = this.precisePosition;
        }

        try {
            // Read speed
            if (speedField != null) {
                double rawSpeed = speedField.getDouble(createTrainRef);
                this.currentSpeed = Math.abs(rawSpeed);
                this.direction = rawSpeed >= 0;
            }

// MaxSpeed watermark
            if (currentSpeed > maxSpeedWatermark) {
                maxSpeedWatermark = currentSpeed;
            }
            if (throttleField != null) {
                createThrottle = throttleField.getDouble(createTrainRef);
            }
            // maxSpeed = watermark (always valid, never 0)
            this.maxSpeed = maxSpeedWatermark;

            // Read derailed flag
            if (derailedField != null) {
                this.derailed = derailedField.getBoolean(createTrainRef);
            }

            boolean wasPlayerControlled = this.playerControlled;
            this.playerControlled = detectPlayerRiding(level);
            if (this.playerControlled) {
                com.fizzylovely.railwayevolution.ai.priority.TrainPriorityRegistry.getInstance()
                        .setPlayerControlled(this.trainId);
            } else if (wasPlayerControlled) {
                com.fizzylovely.railwayevolution.ai.priority.TrainPriorityRegistry.getInstance()
                        .clearPlayerControlled(this.trainId);
                wakeCreateNavigation();
            }

            // Read navigation distance
            if (navigationField != null) {
                Object nav = navigationField.get(createTrainRef);
                if (nav != null) {
                    Field distField = findField(nav.getClass(), "distanceToDestination");
                    if (distField != null) {
                        this.distToDestination = distField.getDouble(nav);
                    }

// Read Create's signal state
                    if (navWaitingForSignalField == null) {
                        navWaitingForSignalField = findField(nav.getClass(), "waitingForSignal");
                        navDistToSignalField = findField(nav.getClass(), "distanceToSignal");
                    }
                    if (navWaitingForSignalField != null) {
                        Object wfs = navWaitingForSignalField.get(nav);
                        createWaitingForSignal = (wfs != null);
                        if (createWaitingForSignal && navDistToSignalField != null) {
                            createDistToSignal = navDistToSignalField.getDouble(nav);
                        } else {
                            createDistToSignal = Double.MAX_VALUE;
                        }
                    }
                }
            }

// Read Create's actual acceleration rate
            if (accelerationMethod != null) {
                try {
                    Object result = accelerationMethod.invoke(createTrainRef);
                    if (result instanceof Number) {
                        createAcceleration = ((Number) result).doubleValue();
                    }
                } catch (Exception ignored) {}
            }

// Read TravellingPoint.blocked
            createBlocked = false;
            if (carriagesField != null) {
                try {
                    Object carriagesList = carriagesField.get(createTrainRef);
                    if (carriagesList instanceof java.util.List<?>) {
                        java.util.List<?> carriages = (java.util.List<?>) carriagesList;
                        if (!carriages.isEmpty()) {
                            Object firstCarriage = carriages.get(0);
                            // Carriage.getLeadingPoint() -> TravellingPoint
                            try {
                                java.lang.reflect.Method getLP = findMethod(firstCarriage.getClass(), "getLeadingPoint");
                                Object leadTP = getLP.invoke(firstCarriage);
                                if (leadTP != null) {
                                    Field blockedF = findField(leadTP.getClass(), "blocked");
                                    if (blockedF != null) {
                                        createBlocked = blockedF.getBoolean(leadTP);
                                    }
                                }
                            } catch (Exception ignored) {}
                        }
                    }
                } catch (Exception ignored) {}
            }

// Read stress array
            if (stressField != null) {
                try {
                    Object stressObj = stressField.get(createTrainRef);
                    if (stressObj instanceof double[]) {
                        createStress = (double[]) stressObj;
                    }
                } catch (Exception ignored) {}
            }

            // Read train display name (lazily, since reflection is expensive)
            if (trainDisplayName.isEmpty()) {
                try {
                    Field nameField = findField(createTrainRef.getClass(), "name");
                    if (nameField != null) {
                        Object nameObj = nameField.get(createTrainRef);
                        if (nameObj != null) {
                            // Create stores train name as MutableComponent or plain String
                            trainDisplayName = nameObj.toString();
                            if (trainDisplayName.length() > 24)
                                trainDisplayName = trainDisplayName.substring(0, 24);
                        }
                    }
                } catch (Exception ignored) {
                }
            }

            // Read carriages and extract position
            if (carriagesField != null) {
                List<?> carriages = (List<?>) carriagesField.get(createTrainRef);
                this.carriageCount = carriages != null ? carriages.size() : 1;

// Precise train length via getTotalLength() ()
                if (getTotalLengthMethod == null && createTrainRef != null) {
                    getTotalLengthMethod = findMethod(createTrainRef.getClass(), "getTotalLength");
                }
                if (getTotalLengthMethod != null) {
                    try {
                        this.trainLength = (int) getTotalLengthMethod.invoke(createTrainRef);
                    } catch (Exception e) {
                        this.trainLength = this.carriageCount * 6; // fallback
                    }
                } else {
                    // Fallback: use carriageSpacing list if available
                    int spacingTotal = 0;
                    try {
                        Field spacingField = findField(createTrainRef.getClass(), "carriageSpacing");
                        if (spacingField != null) {
                            List<?> spacing = (List<?>) spacingField.get(createTrainRef);
                            if (spacing != null) {
                                for (Object s : spacing) {
                                    if (s instanceof Number n) spacingTotal += n.intValue();
                                }
                            }
                        }
                    } catch (Exception ignored) {}
                    this.trainLength = Math.max(6, spacingTotal + this.carriageCount * 3);
                }

                if (carriages != null && !carriages.isEmpty()) {
                    BlockPos pos = extractPositionFromCarriage(carriages.get(0), level);
                    if (pos != null) {
                        this.currentPosition = pos;
                    } else {
                        CreateRailwayMod.aiWarn("[AI] Train {} position is NULL — all extraction methods failed",
                                shortId);
                    }
                }
            } else {
                CreateRailwayMod.aiWarn("[AI] Train {} has no carriagesField — reflection incomplete",
                        shortId);
            }

            // Update heading vector from movement
            updateHeading();

            // Read TrackGraph data for same-track detection
            readTrackGraphData();

// Register in train registries ()
            long gameTick = lastKnownLevel != null ? lastKnownLevel.getGameTime() : 0;
            StoppedTrainRegistry.getInstance().update(
                    trainId, currentSpeed, precisePosition, currentPosition,
                    trainLength, headingX, headingZ, derailed, gameTick, myGraph);
            MovingTrainRegistry.getInstance().update(
                    trainId, currentSpeed, precisePosition, currentPosition,
                    trainLength, headingX, headingZ, derailed, gameTick, myGraph);

        } catch (Exception e) {
            CreateRailwayMod.LOGGER.error("[AI] Data read error for train {}",
                    shortId, e);
        }
    }

    // Recompute normalized heading unit vector from position delta.
    private void updateHeading() {
        boolean movedThisTick = false;

        // Prefer precise Vec3 positions for sub-block accuracy
        if (previousPrecisePosition != null && precisePosition != null) {
            double dx = precisePosition.x - previousPrecisePosition.x;
            double dz = precisePosition.z - previousPrecisePosition.z;
            double len = Math.sqrt(dx * dx + dz * dz);
            if (len > 0.01) {
                this.headingX = dx / len;
                this.headingZ = dz / len;
                this.headingFromMovement = true;
                movedThisTick = true;
            }
        }
        // Fallback to BlockPos if Vec3 not available
        else if (previousPosition != null && currentPosition != null
                && !previousPosition.equals(currentPosition)) {
            double dx = currentPosition.getX() - previousPosition.getX();
            double dz = currentPosition.getZ() - previousPosition.getZ();
            double len = Math.sqrt(dx * dx + dz * dz);
            if (len > 0.001) {
                this.headingX = dx / len;
                this.headingZ = dz / len;
                this.headingFromMovement = true;
                movedThisTick = true;
            }
        }

// Curve tangent correction ()
        
        // apply correction ALWAYS when on a curve, not just when moving.
        if (myLeadingEdge != null && myLeadingNode2 != null) {
            boolean isCurve = false;
            if (isTurnMethod != null) {
                try {
                    isCurve = Boolean.TRUE.equals(isTurnMethod.invoke(myLeadingEdge));
                } catch (Exception ignored) {
                }
            }
            if (isCurve) {
                double[] n1xz = getNodeXZ(myLeadingNode1);
                double[] n2xz = getNodeXZ(myLeadingNode2);
                Vec3 refPos = precisePosition != null ? precisePosition
                        : (currentPosition != null ? new Vec3(currentPosition.getX() + 0.5,
                                0, currentPosition.getZ() + 0.5) : null);
                if (refPos != null && n2xz != null) {
                    double[] curveGeo = calculateCurveTangent(refPos, n1xz, n2xz, myLeadingEdge);
                    if (curveGeo != null) {
                        this.headingX = curveGeo[0];
                        this.headingZ = curveGeo[1];
                        this.headingFromMovement = true;
                    } else {
                        // Fallback to chord if 3-point circle calculation couldn't resolve
                        double toDx = n2xz[0] + 0.5 - refPos.x;
                        double toDz = n2xz[1] + 0.5 - refPos.z;
                        double toLen = Math.sqrt(toDx * toDx + toDz * toDz);
                        if (toLen > 0.5) {
                            this.headingX = toDx / toLen;
                            this.headingZ = toDz / toLen;
                            this.headingFromMovement = true;
                        }
                    }
                }
            }
        }

        // If heading is still unknown but train has a direction flag, use ±Z as
        if (headingX == 0 && headingZ == 0) {
            this.headingZ = direction ? 1.0 : -1.0;
            this.headingFromMovement = false;
        }
        // When stopped on STRAIGHT track, KEEP the last movement-based heading
    }

    // Calculates the exact center of curvature (Xc, Zc) and the true
    private double[] calculateCurveTangent(Vec3 trainPos, double[] n1xz, double[] n2xz, Object edge) {
        if (trainPos == null || n1xz == null || n2xz == null) return null;
        double x1 = n1xz[0] + 0.5, z1 = n1xz[1] + 0.5; // Node1 (curve start)
        double x3 = n2xz[0] + 0.5, z3 = n2xz[1] + 0.5; // Node2 (curve end)

        double x2 = 0, z2 = 0;
        boolean hasMid = false;

        // Try sampling Bezier curve midpoint (t=0.5) from TrackEdge.turn
        if (edge != null) {
            try {
                if (edgeTurnField == null) {
                    edgeTurnField = findField(edge.getClass(), "turn");
                }
                if (edgeTurnField != null) {
                    Object turn = edgeTurnField.get(edge);
                    if (turn != null) {
                        if (bezierGetPositionMethod == null) {
                            bezierGetPositionMethod = findMethod(turn.getClass(), "getPosition", float.class);
                        }
                        if (bezierGetPositionMethod != null) {
                            Object res = bezierGetPositionMethod.invoke(turn, 0.5f);
                            if (res instanceof Vec3 v) {
                                x2 = v.x;
                                z2 = v.z;
                                hasMid = true;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        // Fallback: use current train position as the 3rd point if it's not at
        if (!hasMid) {
            double d1 = (trainPos.x - x1) * (trainPos.x - x1) + (trainPos.z - z1) * (trainPos.z - z1);
            double d3 = (trainPos.x - x3) * (trainPos.x - x3) + (trainPos.z - z3) * (trainPos.z - z3);
            if (d1 > 1.0 && d3 > 1.0) {
                x2 = trainPos.x;
                z2 = trainPos.z;
                hasMid = true;
            }
        }

        if (!hasMid) return null;

        // Circumcenter formula of 3 points (A, B, C)
        double d = 2.0 * (x1 * (z2 - z3) + x2 * (z3 - z1) + x3 * (z1 - z2));
        if (Math.abs(d) < 1e-4) return null; // Collinear / straight line

        double x1SqZ1Sq = x1 * x1 + z1 * z1;
        double x2SqZ2Sq = x2 * x2 + z2 * z2;
        double x3SqZ3Sq = x3 * x3 + z3 * z3;

        double centerX = (x1SqZ1Sq * (z2 - z3) + x2SqZ2Sq * (z3 - z1) + x3SqZ3Sq * (z1 - z2)) / d;
        double centerZ = (x1SqZ1Sq * (x3 - x2) + x2SqZ2Sq * (x1 - x3) + x3SqZ3Sq * (x2 - x1)) / d;

        // Radius vector from center to current train position
        double rx = trainPos.x - centerX;
        double rz = trainPos.z - centerZ;
        double rLen = Math.sqrt(rx * rx + rz * rz);
        if (rLen < 0.1) return null;

        // Tangent vector is perpendicular to the radius: (-rz, rx)
        double tanX = -rz / rLen;
        double tanZ = rx / rLen;

        // Orient toward node2
        double toEndDx = x3 - trainPos.x;
        double toEndDz = z3 - trainPos.z;
        if (tanX * toEndDx + tanZ * toEndDz < 0) {
            tanX = -tanX;
            tanZ = -tanZ;
        }

        return new double[] { tanX, tanZ, centerX, centerZ, rLen };
    }

    // : Update train registries without running full AI logic.
    private void updateRegistries(long currentTick) {
        long gameTick = lastKnownLevel != null ? lastKnownLevel.getGameTime() : currentTick;
        StoppedTrainRegistry.getInstance().update(
                trainId, currentSpeed, precisePosition, currentPosition,
                trainLength, headingX, headingZ, derailed, gameTick, myGraph);
        MovingTrainRegistry.getInstance().update(
                trainId, currentSpeed, precisePosition, currentPosition,
                trainLength, headingX, headingZ, derailed, gameTick, myGraph);
    }

    // Read track-graph data from Create's Train object
    private void readTrackGraphData() {
        myOccupiedSignalGroups.clear();
        myLeadingEdge = null;
        myTrailingEdge = null;
        myGraph = null;
        myLeadingNode1 = null;
        myLeadingNode2 = null;
        myLeadingEdgePos = 0;

        try {
            // Train.graph
            if (graphField != null) {
                myGraph = graphField.get(createTrainRef);
            }

            // Train.occupiedSignalBlocks (Map<UUID, UUID>)
            if (occupiedSignalBlocksField != null) {
                Object osbObj = occupiedSignalBlocksField.get(createTrainRef);
                if (osbObj instanceof Map<?, ?> map) {
                    for (Object key : map.keySet()) {
                        if (key instanceof UUID uuid) {
                            myOccupiedSignalGroups.add(uuid);
                        }
                    }
                }
            }

            // Read leading edge of first carriage and trailing edge of last carriage
            if (carriagesField != null) {
                List<?> carriages = (List<?>) carriagesField.get(createTrainRef);
                if (carriages != null && !carriages.isEmpty()) {
                    // First carriage -> full TravellingPoint data (edge, node1, node2
                    Object firstCarriage = carriages.get(0);
                    extractLeadingPointData(firstCarriage);
                    // Last carriage -> getTrailingPoint() -> .edge
                    Object lastCarriage = carriages.get(carriages.size() - 1);
                    myTrailingEdge = extractEdge(lastCarriage, "getTrailingPoint");
                }
            }

            // Fallback: restore last-known edge/node data for stopped trains.
            if (myLeadingEdge == null && myLastLeadingEdge != null) {
                myLeadingEdge = myLastLeadingEdge;
                myLeadingEdgePos = myLastLeadingEdgePos;
            }
            if (myLeadingNode1 == null && myLastLeadingNode1 != null) {
                myLeadingNode1 = myLastLeadingNode1;
            }
            if (myLeadingNode2 == null && myLastLeadingNode2 != null) {
                myLeadingNode2 = myLastLeadingNode2;
            }

// Pre-compute reverse edge for global scan maps.
            myReverseLeadingEdge = null;
            if (myLeadingNode1 != null && myLeadingNode2 != null && myLeadingEdge != null) {
                initGraphWalkReflection(); // ensure getConnectionsFromMethod is ready
                Map<Object, Object> revConns = invokeGetConnectionsFrom(myLeadingNode2);
                if (revConns != null) {
                    myReverseLeadingEdge = revConns.get(myLeadingNode1);
                }
            }
        } catch (Exception e) {
            CreateRailwayMod.LOGGER.error("Reflection/Runtime error in TrainAIController: ", e);
        }
        // Update the beam width based on whether our leading edge is a curve or
        updateBeamTolerance();
        // Build route next-hop map for BFS side-track filtering
        updateRouteNextHop();
        // Update RNSA Physical TrainFootprint
        updateRNSAFootprint();
    }

    // RNSA Layer 1: Construct multi-edge TrainFootprint from Create's
    private void updateRNSAFootprint() {
        if (createTrainRef == null || carriagesField == null) return;
        try {
            List<?> carriages = (List<?>) carriagesField.get(createTrainRef);
            if (carriages == null || carriages.isEmpty()) return;

            List<com.fizzylovely.railwayevolution.rnsa.racs.RailOccupancy> spans = new ArrayList<>();
            for (Object carriage : carriages) {
                Method getLeading = findMethod(carriage.getClass(), "getLeadingPoint");
                Method getTrailing = findMethod(carriage.getClass(), "getTrailingPoint");
                if (getLeading == null || getTrailing == null) continue;

                Object leadTp = getLeading.invoke(carriage);
                Object trailTp = getTrailing.invoke(carriage);
                if (leadTp == null || trailTp == null) continue;

                if (tpPositionField == null) {
                    tpPositionField = findField(leadTp.getClass(), "position");
                    tpNode1Field = findField(leadTp.getClass(), "node1");
                    tpNode2Field = findField(leadTp.getClass(), "node2");
                }
                Field edgeF = findField(leadTp.getClass(), "edge");
                if (edgeF == null || tpPositionField == null) continue;

                Object leadEdge = edgeF.get(leadTp);
                Object trailEdge = edgeF.get(trailTp);
                double leadPos = tpPositionField.getDouble(leadTp);
                double trailPos = tpPositionField.getDouble(trailTp);

                if (leadEdge != null) {
                    long leadKey = (long) System.identityHashCode(leadEdge);
                    if (tpNode1Field != null && tpNode2Field != null) {
                        Object n1 = tpNode1Field.get(leadTp);
                        Object n2 = tpNode2Field.get(leadTp);
                        if (n1 != null && n2 != null) {
                            Field netIdF = findField(n1.getClass(), "netId");
                            if (netIdF != null) {
                                int id1 = netIdF.getInt(n1);
                                int id2 = netIdF.getInt(n2);
                                leadKey = ((long) Math.min(id1, id2) << 32) | ((long) Math.max(id1, id2) & 0xFFFFFFFFL);
                            }
                        }
                    }
                    spans.add(new com.fizzylovely.railwayevolution.rnsa.racs.RailOccupancy(
                            leadKey, Math.min(leadPos, trailPos), Math.max(leadPos, trailPos)));
                }
            }

            com.fizzylovely.railwayevolution.rnsa.roe.RailOccupancyEngine.getInstance()
                    .updatePhysicalFootprint(this.trainId, spans);
        } catch (Exception ignored) {}
    }

    // Dynamically set currentBeamTolerance based on TrackEdge.isTurn()
    private void updateBeamTolerance() {
        if (myLeadingEdge == null) {
            currentBeamTolerance = BEAM_LATERAL_TOLERANCE;
            return;
        }
        // Resolve isTurn() method lazily once
        initIsTurnMethod(myLeadingEdge);
        if (isTurnMethod == null) {
            currentBeamTolerance = BEAM_LATERAL_TOLERANCE;
            return;
        }
        try {
            boolean isCurve = Boolean.TRUE.equals(isTurnMethod.invoke(myLeadingEdge));
            currentBeamTolerance = isCurve ? BEAM_LATERAL_TOLERANCE_CURVE : BEAM_LATERAL_TOLERANCE;
// Curve-exit lane merge detection
            if (wasOnCurvedEdge && !isCurve && curveExitTick < 0) {
                curveExitTick = Long.MAX_VALUE; // will be set to real tick in tick()
            }
            wasOnCurvedEdge = isCurve;
        } catch (Exception e) {
            currentBeamTolerance = BEAM_LATERAL_TOLERANCE;
        }
    }

    // Extract TravellingPoint.edge from a Carriage via the named method
    private Object extractEdge(Object carriage, String pointMethodName) {
        try {
            Method getPoint = findMethod(carriage.getClass(), pointMethodName);
            if (getPoint != null) {
                Object tp = getPoint.invoke(carriage);
                if (tp != null) {
                    Field edgeField = findField(tp.getClass(), "edge");
                    if (edgeField != null) {
                        return edgeField.get(tp);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    // Get the XZ world-position of a Create TrackNode.
    private double[] getNodeXZ(Object node) {
        if (node == null)
            return null;
        try {
            if (nodeGetLocationMethod == null)
                nodeGetLocationMethod = findMethod(node.getClass(), "getLocation");
            if (nodeGetLocationMethod == null)
                return null;
            Object loc = nodeGetLocationMethod.invoke(node);
            if (loc instanceof net.minecraft.core.Vec3i v) {
                nodeCoordBuf[0] = v.getX();
                nodeCoordBuf[1] = v.getZ();
                return nodeCoordBuf;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    // Get node location as {X, Y, Z} for 3D junction keys.
    private double[] getNodeXYZ(Object node) {
        if (node == null)
            return null;
        try {
            if (nodeGetLocationMethod == null)
                nodeGetLocationMethod = findMethod(node.getClass(), "getLocation");
            if (nodeGetLocationMethod == null)
                return null;
            Object loc = nodeGetLocationMethod.invoke(node);
            if (loc instanceof net.minecraft.core.Vec3i v) {
                nodeCoordBuf[0] = v.getX();
                nodeCoordBuf[1] = v.getY();
                nodeCoordBuf[2] = v.getZ();
                return nodeCoordBuf;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    // Extract full TravellingPoint data from the leading carriage
    private void extractLeadingPointData(Object carriage) {
        myLeadingEdge = null;
        myLeadingNode1 = null;
        myLeadingNode2 = null;
        myLeadingEdgePos = 0;
        try {
            Method getPoint = findMethod(carriage.getClass(), "getLeadingPoint");
            if (getPoint == null)
                return;
            Object tp = getPoint.invoke(carriage);
            if (tp == null)
                return;

            // Lazily cache TravellingPoint field references
            if (tpNode1Field == null) {
                tpNode1Field = findField(tp.getClass(), "node1");
                tpNode2Field = findField(tp.getClass(), "node2");
                tpPositionField = findField(tp.getClass(), "position");
            }

            Field edgeField = findField(tp.getClass(), "edge");
            if (edgeField != null)
                myLeadingEdge = edgeField.get(tp);
            if (tpNode1Field != null)
                myLeadingNode1 = tpNode1Field.get(tp);
            if (tpNode2Field != null)
                myLeadingNode2 = tpNode2Field.get(tp);
            if (tpPositionField != null)
                myLeadingEdgePos = tpPositionField.getDouble(tp);
        } catch (Exception ignored) {
        }

        // Persist non-null data so same-track detection still works after
        if (myLeadingEdge != null) {
            myLastLeadingEdge = myLeadingEdge;
            myLastLeadingEdgePos = myLeadingEdgePos;
        }
        if (myLeadingNode1 != null)
            myLastLeadingNode1 = myLeadingNode1;
        if (myLeadingNode2 != null)
            myLastLeadingNode2 = myLeadingNode2;

        // Direction check against edge
        isWrongWay = false;
        double[] n2xz = getNodeXZ(myLeadingNode2);
        if (n2xz != null && currentPosition != null) {
            double toDx = n2xz[0] - currentPosition.getX();
            double toDz = n2xz[1] - currentPosition.getZ();
            double toLen = Math.sqrt(toDx * toDx + toDz * toDz);
            if (toLen > 1.0) { // only when farther than 1 block — avoids noise at the node itself
                double dot = (toDx / toLen) * headingX + (toDz / toLen) * headingZ;
                isWrongWay = (dot < -0.25); // −0.25: clearly moving AWAY from target node
            }
        }
    }

    // Extract world position from a Create Carriage object.
    private BlockPos extractPositionFromCarriage(Object carriage, ServerLevel level) {
        try {
            Method anyAvailableEntity = findMethod(carriage.getClass(), "anyAvailableEntity");
            if (anyAvailableEntity != null) {
                Object entity = anyAvailableEntity.invoke(carriage);
                if (entity instanceof net.minecraft.world.entity.Entity e && e.isAlive()) {
                    this.precisePosition = e.position();
                    return BlockPos.containing(e.getX(), e.getY(), e.getZ());
                }
            }
        } catch (Exception e) {
            CreateRailwayMod.LOGGER.error("Reflection/Runtime error in TrainAIController: ", e);
        }

        // Try Carriage.entities
        try {
            Field entitiesField = findField(carriage.getClass(), "entities");
            if (entitiesField != null) {
                Object entitiesObj = entitiesField.get(carriage);
                if (entitiesObj instanceof Map<?, ?> map) {
                    for (Object dce : map.values()) {
                        Field posField = findField(dce.getClass(), "positionAnchor");
                        if (posField != null) {
                            Object posAnchor = posField.get(dce);
                            if (posAnchor instanceof Vec3 v && (v.x != 0 || v.y != 0 || v.z != 0)) {
                                this.precisePosition = v;
                                return BlockPos.containing(v);
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            CreateRailwayMod.LOGGER.error("Reflection/Runtime error in TrainAIController: ", e);
        }

// Approach 2: bogeys -> CarriageBogey.getAnchorPosition() -> Vec3
        try {
            Field bogeysField = findField(carriage.getClass(), "bogeys");
            if (bogeysField != null) {
                Object bogeys = bogeysField.get(carriage);
                if (bogeys != null) {
                    // Couple.getFirst() returns the leading bogey
                    Method getFirst = findMethod(bogeys.getClass(), "getFirst");
                    if (getFirst != null) {
                        Object firstBogey = getFirst.invoke(bogeys);
                        if (firstBogey != null) {
                            // CarriageBogey.getAnchorPosition() returns Vec3
                            Method getAnchor = findMethod(firstBogey.getClass(), "getAnchorPosition");
                            if (getAnchor != null) {
                                Object anchor = getAnchor.invoke(firstBogey);
                                if (anchor instanceof Vec3 v && (v.x != 0 || v.y != 0 || v.z != 0)) {
                                    this.precisePosition = v;
                                    return BlockPos.containing(v);
                                }
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            CreateRailwayMod.LOGGER.error("Reflection/Runtime error in TrainAIController: ", e);
        }

        return null;
    }

// Obstacle Detection

    // TrackGraph-based forward scanner.
    private TrainAIController scanForObstacleController(ServerLevel level) {
        if (currentPosition == null)
            return null;

        long currentTick = level.getGameTime();

        // Expire bypass mode by time
        if (bypassingTrainId != null && currentTick >= bypassModeUntilTick) {
            CreateRailwayMod.aiLog("[AI] Train {} bypass-ignore expired for {}",
                    shortId,
                    bypassingTrainId.toString().substring(0, 8));
            bypassingTrainId = null;
        }

        double baseRange = RailwayConfig.obstacleDetectionRange.get();
        // Dynamic lookahead scaling for long tracks / high speeds:
        double decelRate = Math.max(0.02, getDecelRate());
        double stoppingDist = (currentSpeed * currentSpeed) / (2.0 * decelRate);
        double reactionDist = Math.abs(currentSpeed) * 25.0; // ~1.25 sec reaction horizon
        double range = Math.max(baseRange, stoppingDist + reactionDist + 15.0);

// PRIMARY: Graph-walk scanner (topology-aware, curve-proof)
        TrainAIController graphHit = graphWalkScan(range);
        if (graphHit != null) {
// Vector filter: departing train
            if (graphHitIsDeparting && graphDistanceToObstacle > BUFFER_CLEARANCE * bufferScale) {
                CreateRailwayMod.aiDebug(
                        "[AI] Train {} sees departing train {} (dist={}) — skipping brake",
                        shortId,
                        graphHit.shortId,
                        (int) graphDistanceToObstacle);
                return null;
            }
            // Departing but within BUFFER_CLEARANCE - treat as normal obstacle
            if (graphHitIsDeparting)
                graphHitIsDeparting = false;
            this.obstaclePosition = graphHit.currentPosition;
            this.obstacleTrainId = graphHit.trainId;

// Proactive detour
            
            // Backoff (): if the train doesn't move after the cancel (Create failed
            if (graphFoundFreeDetour && graphDistanceToObstacle > 30.0 && currentPosition != null) {
                // Reset retry counter if the train has actually moved since last attempt
                if (proactiveDetourPos != null
                        && distanceBetweenPos(currentPosition, proactiveDetourPos) >= 3.0) {
                    proactiveDetourRetries = 0;
                }
                long detourCooldown = (long) REROUTE_COOLDOWN_TICKS << Math.min(3, proactiveDetourRetries);
                boolean cooldownMet = proactiveDetourTick < 0
                        || (level.getGameTime() - proactiveDetourTick) >= detourCooldown;
                if (cooldownMet && proactiveDetourRetries < 3) {
                    // Count as a retry only when position hasn't changed (detour didn't
                    if (proactiveDetourPos != null
                            && distanceBetweenPos(currentPosition, proactiveDetourPos) < 3.0) {
                        proactiveDetourRetries++;
                    }
                    proactiveDetourTick = level.getGameTime();
                    proactiveDetourPos = currentPosition;
                    lastRerouteTick = level.getGameTime();
                    cancelCreateNavigation();
                    CreateRailwayMod.aiLog("[AI] Train {} proactive detour"
                            + " (blocked={}, free alt branch, dist={}b, retry={})",
                            shortId,
                            graphHit.shortId,
                            (int) graphDistanceToObstacle, proactiveDetourRetries);
                    // Do NOT set bypassingTrainId - see original comment above.
                    return null;
                }
                // Detour exhausted - fall through to normal braking (safe graduated
                if (proactiveDetourRetries >= 3) {
                    CreateRailwayMod.aiDebug(
                            "[AI] Train {} detour gave up after {} retries — normal braking",
                            shortId, proactiveDetourRetries);
                }
            }
        }

// StoppedTrainRegistry scan ()
        if (graphHit == null && (precisePosition != null || currentPosition != null)) {
            Vec3 myPos = precisePosition != null ? precisePosition
                    : Vec3.atCenterOf(currentPosition);
            List<StoppedTrainRegistry.StoppedTrain> stoppedNearby =
                    StoppedTrainRegistry.getInstance().getNearby(
                            myPos, range, trainId, myGraph);

            for (StoppedTrainRegistry.StoppedTrain stopped : stoppedNearby) {
                // Skip bypassed train
                if (isIgnoringDisputedTrain(stopped.trainId))
                    continue;

                // Y-level filter (ignore trains on different elevations)
                Vec3 stPos = stopped.precisePosition != null ? stopped.precisePosition
                        : Vec3.atCenterOf(stopped.blockPosition);
                if (Math.abs(myPos.y - stPos.y) > 10) continue;

                // Direction filter: only detect trains AHEAD of us (dot > -0.3)
                double toX = stPos.x - myPos.x;
                double toZ = stPos.z - myPos.z;
                if (headingX != 0 || headingZ != 0) {
                    double toLen = Math.sqrt(toX * toX + toZ * toZ);
                    if (toLen > 0.5) {
                        double dot = (toX / toLen) * headingX + (toZ / toLen) * headingZ;
                        if (dot < -0.3) continue; // clearly behind us
                    }
                }

                // Found a stopped train ahead - get its controller for full data
                TrainAIManager regMgr = TrainAIManager.getInstance();
                if (regMgr != null) {
                    TrainAIController stoppedCtrl = regMgr.getController(stopped.trainId);
                    if (stoppedCtrl != null) {
                        // Parallel track filter:
                        boolean sameTrack = isOnSameTrack(stoppedCtrl);
                        if (!sameTrack) {
                            if (graphScanRan) continue; // Graph scanner confirmed our track is clear!
                            double perp = Math.abs(toX * headingZ - toZ * headingX);
                            if (perp > currentBeamTolerance) continue; // clearly on parallel/adjacent track
                        }

                        double edgeDist = distanceBetween(this, stoppedCtrl);
                        graphDistanceToObstacle = edgeDist;
                        graphScanActive = true;
                        obstaclePosition = stopped.blockPosition;
                        obstacleTrainId = stopped.trainId;
                        CreateRailwayMod.aiDebug(
                                "[AI] Train {} found STOPPED {} via registry (gap={}b, derailed={})",
                                shortId,
                                stoppedCtrl.shortId,
                                String.format("%.1f", edgeDist),
                                stopped.derailed);
                        return stoppedCtrl;
                    }
                }
            }
        }

// MovingTrainRegistry scan ()
        if (graphHit == null && (precisePosition != null || currentPosition != null)) {
            Vec3 myPos = precisePosition != null ? precisePosition
                    : Vec3.atCenterOf(currentPosition);
            List<MovingTrainRegistry.MovingTrain> movingNearby =
                    MovingTrainRegistry.getInstance().getNearby(
                            myPos, range, trainId, myGraph);

            for (MovingTrainRegistry.MovingTrain moving : movingNearby) {
                // Skip bypassed / disputed train
                if (isIgnoringDisputedTrain(moving.trainId))
                    continue;

                Vec3 mtPos = moving.precisePosition != null ? moving.precisePosition
                        : Vec3.atCenterOf(moving.blockPosition);

                // Y-level filter
                if (Math.abs(myPos.y - mtPos.y) > 10) continue;

                // Direction filter: must be roughly AHEAD (dot > 0.1)
                double toX = mtPos.x - myPos.x;
                double toZ = mtPos.z - myPos.z;
                if (headingX != 0 || headingZ != 0) {
                    double toLen = Math.sqrt(toX * toX + toZ * toZ);
                    if (toLen > 0.5) {
                        double dot = (toX / toLen) * headingX + (toZ / toLen) * headingZ;
                        if (dot < 0.1) continue; // not ahead of us
                    }
                }

                // Get the controller for full distance math
                TrainAIManager movMgr = TrainAIManager.getInstance();
                if (movMgr == null) continue;
                TrainAIController movingCtrl = movMgr.getController(moving.trainId);
                if (movingCtrl == null) continue;

                // Parallel track filter:
                boolean sameTrack = isOnSameTrack(movingCtrl);
                if (!sameTrack) {
                    if (graphScanRan) continue; // Graph scanner confirmed our track is clear!
                    double perp = Math.abs(toX * headingZ - toZ * headingX);
                    if (perp > currentBeamTolerance) continue; // on parallel track
                }

                double edgeDist = distanceBetween(this, movingCtrl);

                // Only trigger if close enough to matter (within braking distance)
                double brakeDist = (currentSpeed * currentSpeed) / (2 * getDecelRate()) + BUFFER_CRITICAL * bufferScale;
                if (edgeDist > brakeDist && edgeDist > 30) continue;

                // TTC check: only brake if we're actually closing on this train
                MovingTrainRegistry.MovingTrain myMoving =
                        MovingTrainRegistry.getInstance().get(trainId);
                if (myMoving != null) {
                    int ttc = MovingTrainRegistry.estimateTTC(myMoving, moving);
                    if (ttc > 100) continue; // > 5 seconds TTC — not urgent
                }

                graphDistanceToObstacle = edgeDist;
                graphScanActive = true;
                obstaclePosition = moving.blockPosition;
                obstacleTrainId = moving.trainId;
                CreateRailwayMod.aiDebug(
                        "[AI] Train {} found MOVING {} via registry (gap={}b, speed={})",
                        shortId,
                        movingCtrl.shortId,
                        String.format("%.1f", edgeDist),
                        String.format("%.2f", moving.speed));
                return movingCtrl;
            }
        }

// Ultra-close emergency scan (runs REGARDLESS of graphScanRan)
        
        // This unconditional scan fires on ANY train within BUFFER_CRITICAL * 2
        if (currentPosition != null) {
            TrainAIManager ultraMgr = TrainAIManager.getInstance();
            if (ultraMgr != null) {
                for (TrainAIController ultraOther : ultraMgr.getAllControllers()) {
                    if (isIgnoringDisputedTrain(ultraOther))
                        continue;
                    if (ultraOther.currentPosition == null)
                        continue;
                    if (myGraph != null && ultraOther.myGraph != null && myGraph != ultraOther.myGraph)
                        continue;
                    int dy = Math.abs(currentPosition.getY() - ultraOther.currentPosition.getY());
                    if (dy > 10)
                        continue;
                    double physDist = distanceBetween(this, ultraOther);
                    if (physDist > BUFFER_CRITICAL * bufferScale * 2)
                        continue; // only within 12 blocks
                    // Must not be clearly BEHIND us
                    if (headingFromMovement) {
                        double tox = ultraOther.currentPosition.getX() - currentPosition.getX();
                        double toz = ultraOther.currentPosition.getZ() - currentPosition.getZ();
                        double dot = tox * headingX + toz * headingZ;
                        if (dot < -2.0)
                            continue; // clearly behind
// player-controlled trains skip perpDist filter
                        if (!ultraOther.playerControlled) {
                            double perpDist = Math.abs(tox * headingZ - toz * headingX);
                            if (perpDist > 2.0) continue; // clearly on a parallel track (3+ blocks)
                        }
                    }
                    // Same-track check: skip for player trains (no graph data yet)
                    if (!ultraOther.playerControlled) {
                        boolean ultraSame = isOnSameTrack(ultraOther);
                        boolean ultraNoData = !hasSufficientTrackData() || !ultraOther.hasSufficientTrackData();
                        if (!ultraSame && !ultraNoData)
                            continue; // different tracks confirmed — skip
                    }
                    graphDistanceToObstacle = physDist;
                    graphScanActive = true;
                    obstaclePosition = ultraOther.currentPosition;
                    obstacleTrainId = ultraOther.trainId;
                    CreateRailwayMod.aiWarn(
                            "[AI] Train {} ULTRA-CLOSE emergency stop ({} blocks) near {} (player={})",
                            shortId,
                            String.format("%.1f", physDist),
                            ultraOther.shortId,
                            ultraOther.playerControlled);
                    return ultraOther;
                }
            }
        }

// Post-BFS proximity safety scan
        
        // Detection ranges (both require isOnSameTrack or noData AND dot > 0.3)
        if (graphScanRan) {
            TrainAIManager proxMgr = TrainAIManager.getInstance();
            if (proxMgr != null && currentPosition != null) {
                for (TrainAIController other : proxMgr.getAllControllers()) {
                    if (isIgnoringDisputedTrain(other))
                        continue;
                    if (other.currentPosition == null)
                        continue;
                    if (myGraph != null && other.myGraph != null && myGraph != other.myGraph)
                        continue;
                    int dy = Math.abs(currentPosition.getY() - other.currentPosition.getY());
                    if (dy > 10)
                        continue;
                    double physDist = distanceBetween(this, other);
                    boolean otherDerailed = other.derailed;
// player trains always count as "stopped" obstacle
                    boolean otherStopped = other.playerControlled || otherDerailed
                            || ((other.currentState == TrainState.TRAFFIC_JAM
                                    || other.currentState == TrainState.WAIT_FOR_CLEARANCE
                                    || other.currentState == TrainState.YIELDING
                                    || other.currentState == TrainState.CRUISING)
                                    && other.currentSpeed < 0.02);
                    // Player trains get extended detection range (20 blocks, same as
                    double proximityThreshold = other.playerControlled ? 20.0
                            : (otherDerailed ? 20.0 : (otherStopped ? 15.0 * bufferScale : BUFFER_CRITICAL * bufferScale));
                    if (physDist > proximityThreshold)
                        continue;
// player trains bypass same-track filter
                    boolean sameTrackConfirmed;
                    boolean noData;
                    if (other.playerControlled) {
                        // Treat player as always on same track within detection range
                        sameTrackConfirmed = true;
                        noData = false;
                    } else {
                        sameTrackConfirmed = isOnSameTrack(other);
                        noData = otherDerailed || !hasSufficientTrackData() || !other.hasSufficientTrackData();
                        if (!sameTrackConfirmed && !noData)
                            continue;
                    }
                    // Heading and lateral checks
                    if (headingFromMovement) {
                        double tox = other.currentPosition.getX() - currentPosition.getX();
                        double toz = other.currentPosition.getZ() - currentPosition.getZ();
                        double dot = tox * headingX + toz * headingZ;
                        double minDot = (otherStopped && sameTrackConfirmed) ? 0.0 : 0.3;
                        if (dot < minDot)
                            continue;
                        // For non-player trains: lateral / parallel track filter (spacing is
                        if (!other.playerControlled) {
                            double perpDist = Math.abs(tox * headingZ - toz * headingX);
                            double perpLimit = otherDerailed ? 3.0 : 2.0;
                            if (perpDist > perpLimit)
                                continue; // too far to the side — parallel track
                        }
                    }
                    graphDistanceToObstacle = physDist;
                    graphScanActive = true;
                    obstaclePosition = other.currentPosition;
                    obstacleTrainId = other.trainId;
                    CreateRailwayMod.aiLog(
                            "[AI] Train {} proximity hit {} (dist={}, player={}, stopped={})",
                            shortId,
                            other.shortId,
                            String.format("%.1f", physDist), other.playerControlled, otherStopped);
                    return other;
                }
            }
            // No closer proximity hit - return graph-walk result
            return graphHit;
        }


// FALLBACK: Signal blocks + edge identity + beam
        TrainAIManager manager = TrainAIManager.getInstance();
        if (manager == null)
            return null;

        TrainAIController closest = null;
        double closestDist = Double.MAX_VALUE;

        for (TrainAIController other : manager.getAllControllers()) {
            if (isIgnoringDisputedTrain(other))
                continue;

            // Different TrackGraph = trains on completely separate railway networks
            if (myGraph != null && other.myGraph != null && myGraph != other.myGraph)
                continue;

            double dist = distanceBetween(this, other);
            if (dist > range)
                continue;

            // Ignore trains on completely different vertical levels
            int dy = Math.abs(currentPosition.getY() - other.currentPosition.getY());
            if (dy > 10)
                continue;

// Same-track check
            boolean sameTrack = isOnSameTrack(other);

            // If BOTH trains have TrackGraph data (signal blocks or edge), the
            boolean useBeamFallback = !hasSufficientTrackData() || !other.hasSufficientTrackData();

            // Parallel track (different tracks, data is reliable) - ignore
            if (!sameTrack && !useBeamFallback)
                continue;

            // Ignore TRAFFIC_JAM trains on a different track - not our concern.
            if (!sameTrack && other.currentState == TrainState.TRAFFIC_JAM)
                continue;

            // Directional filter: only react to trains AHEAD
            if (headingFromMovement) {
                double toOtherX = other.currentPosition.getX() - currentPosition.getX();
                double toOtherZ = other.currentPosition.getZ() - currentPosition.getZ();
                double dot = toOtherX * headingX + toOtherZ * headingZ;
                // On a curve, the train directly ahead may be at up to 90° to our
                double minDot = sameTrack ? -0.5 : 0.15;
                if (dot < minDot)
                    continue; // train is clearly behind us

                if (!sameTrack) {
                    // Beam fallback: only when TrackGraph data is absent
                    double perpDist = Math.abs(toOtherX * headingZ - toOtherZ * headingX);
                    if (perpDist > currentBeamTolerance)
                        continue;
                }
            } else if (!sameTrack) {
                // No heading yet and TrackGraph has no data - skip to be safe
                continue;
            }

            if (dist < closestDist) {
                closest = other;
                closestDist = dist;
            }
        }

        if (closest != null) {
            this.obstaclePosition = closest.currentPosition;
            this.obstacleTrainId = closest.trainId;
        } else {
            this.obstaclePosition = null;
            this.obstacleTrainId = null;
        }

        return closest;
    }

    // Check if another train is on the SAME track as us using Create's
    public boolean isOnSameTrack(TrainAIController other) {
        // TrackGraph identity: different graph objects = completely separate
        if (myGraph != null && other.myGraph != null && myGraph != other.myGraph)
            return false;

        // EXCLUSION: if both have signal data and their groups are disjoint,
        boolean otherHasLivePositionalData = other.myLeadingEdge != null || other.myTrailingEdge != null
                || other.myLeadingNode1 != null || other.myLeadingNode2 != null;
        if (otherHasLivePositionalData
                && !myOccupiedSignalGroups.isEmpty() && !other.myOccupiedSignalGroups.isEmpty()) {
            boolean anyShared = false;
            for (UUID g : myOccupiedSignalGroups) {
                if (other.myOccupiedSignalGroups.contains(g)) {
                    anyShared = true;
                    break;
                }
            }
            if (!anyShared)
                return false; // disjoint signal blocks = different tracks
            // Shared group but a block can span parallel tracks - don't
        }

        // Edge identity: same TrackEdge object = same physical rail.
        Object myEdgeLead = myLeadingEdge != null ? myLeadingEdge : myLastLeadingEdge;
        Object oEdgeLead = other.myLeadingEdge != null ? other.myLeadingEdge : other.myLastLeadingEdge;
        Object oEdgeTrail = other.myTrailingEdge;
        if (myEdgeLead != null && (myEdgeLead == oEdgeLead || myEdgeLead == oEdgeTrail))
            return true;
        if (myTrailingEdge != null && (myTrailingEdge == oEdgeLead || myTrailingEdge == oEdgeTrail))
            return true;

        // Node adjacency: trains sharing a TrackNode are on connected/same
        Object myN1 = myLeadingNode1 != null ? myLeadingNode1 : myLastLeadingNode1;
        Object myN2 = myLeadingNode2 != null ? myLeadingNode2 : myLastLeadingNode2;
        Object oN1 = other.myLeadingNode1 != null ? other.myLeadingNode1 : other.myLastLeadingNode1;
        Object oN2 = other.myLeadingNode2 != null ? other.myLeadingNode2 : other.myLastLeadingNode2;

        // Determine which node (if any) is shared
        Object sharedNode = null;
        if (myN1 != null && (myN1 == oN1 || myN1 == oN2))
            sharedNode = myN1;
        if (sharedNode == null && myN2 != null && (myN2 == oN1 || myN2 == oN2))
            sharedNode = myN2;
        // Check for MULTIPLE shared nodes (both N1 and N2 match) - a strong
        boolean multipleShared = false;
        if (sharedNode != null) {
            if (sharedNode == myN1 && myN2 != null && (myN2 == oN1 || myN2 == oN2))
                multipleShared = true;
            if (sharedNode == myN2 && myN1 != null && (myN1 == oN1 || myN1 == oN2))
                multipleShared = true;
        }
        if (multipleShared)
            return true; // share BOTH nodes → definitely same/reverse rail

        if (sharedNode != null) {
// Junction guard ()
            
            // Distinction
            
            // Detection: if BOTH trains are heading TOWARD the shared node from
            Map<Object, Object> nodeConns = invokeGetConnectionsFrom(sharedNode);
            if (nodeConns != null && nodeConns.size() >= 3) {
                Object myEdgeEff = myLeadingEdge != null ? myLeadingEdge : myLastLeadingEdge;
                Object oEdgeEff = other.myLeadingEdge != null ? other.myLeadingEdge : other.myLastLeadingEdge;
                if (myEdgeEff != null && oEdgeEff != null && myEdgeEff != oEdgeEff) {
                    // Two trains on DIFFERENT edges at a switch / junction (e.g. passing
                    double[] snXZ = getNodeXZ(sharedNode);
                    if (snXZ != null && currentPosition != null && other.currentPosition != null
                            && headingFromMovement && other.headingFromMovement) {
                        double myTox = snXZ[0] - currentPosition.getX();
                        double myToz = snXZ[1] - currentPosition.getZ();
                        double myLen = Math.sqrt(myTox * myTox + myToz * myToz);
                        double otTox = snXZ[0] - other.currentPosition.getX();
                        double otToz = snXZ[1] - other.currentPosition.getZ();
                        double otLen = Math.sqrt(otTox * otTox + otToz * otToz);

                        boolean myConverging = myLen > 1.0
                                && (myTox / myLen * headingX + myToz / myLen * headingZ) > 0.25;
                        boolean otConverging = otLen > 1.0
                                && (otTox / otLen * other.headingX + otToz / otLen * other.headingZ) > 0.25;
                        if (myConverging && otConverging && myLen < 6.0 && otLen < 6.0) {
                            return true; // immediate physical collision zone at the convergence node
                        }
                    }
                    // In all other cases (diverging into 2 paths, parallel passing siding,
                    return false;
                }
                // Same edge or edge unknown:
                return true;
            }
            // Simple node (≤2 connections): node sharing = same track
            return true;
        }

        // No edge/node match - let the 1.1-block beam fallback in the scanner
        return false;
    }

    // Returns true if this train has any TrackGraph data available (signal
    private boolean hasSufficientTrackData() {
        return !myOccupiedSignalGroups.isEmpty() || myLeadingEdge != null || myTrailingEdge != null;
    }

    // Function-style wrapper for getConnectionsFrom.
    Map<Object, Object> getConnectionsFromNode(Object node) {
        return invokeGetConnectionsFrom(node);
    }

    // Function-style wrapper for getEdgeLength - used by
    double getEdgeLengthSafe(Object edge) {
        return getEdgeLength(edge);
    }

// Graph-Walk Scanner

    // Lazily initialize reflection handles for TrackEdge.getLength() and
    private void initGraphWalkReflection() {
        if (getLengthMethod == null && myLeadingEdge != null) {
            getLengthMethod = findMethod(myLeadingEdge.getClass(), "getLength");
        }
        if (getConnectionsFromMethod == null && myGraph != null) {
            // TrackGraph.getConnectionsFrom(TrackNode) - 1-arg method
            for (Method m : myGraph.getClass().getMethods()) {
                if ("getConnectionsFrom".equals(m.getName()) && m.getParameterCount() == 1) {
                    getConnectionsFromMethod = m;
                    break;
                }
            }
        }
    }

    // Build routeNextHop from Navigation.currentPath.
    private void updateRouteNextHop() {
        routeNextHop.clear();
        if (createTrainRef == null || navigationField == null)
            return;

        try {
            Object nav = navigationField.get(createTrainRef);
            if (nav == null)
                return;

            // Lazily discover Navigation.currentPath (confirmed field name via
            if (!navPathReflInit) {
                navPathReflInit = true;
                navCurrentPathField = findField(nav.getClass(), "currentPath");
                if (navCurrentPathField == null)
                    navCurrentPathField = findField(nav.getClass(), "path");
            }
            if (navCurrentPathField == null)
                return;

            Object pathObj = navCurrentPathField.get(nav);
            if (!(pathObj instanceof List<?> pathList) || pathList.isEmpty())
                return;

            for (Object couple : pathList) {
                if (couple == null)
                    continue;

// Extract nodeA (first) and nodeB (second) from Couple<TrackNode>
                Object nodeA = null, nodeB = null;
                Method mFirst = findMethod(couple.getClass(), "getFirst");
                Method mSecond = findMethod(couple.getClass(), "getSecond");
                if (mFirst != null)
                    try {
                        nodeA = mFirst.invoke(couple);
                    } catch (Exception ignored) {
                    }
                if (mSecond != null)
                    try {
                        nodeB = mSecond.invoke(couple);
                    } catch (Exception ignored) {
                    }

                // Fallback: scan every non-static field up the class hierarchy
                if (nodeA == null || nodeB == null) {
                    List<Object> vals = new ArrayList<>(2);
                    Class<?> c = couple.getClass();
                    while (c != null && c != Object.class && vals.size() < 2) {
                        for (Field f : c.getDeclaredFields()) {
                            if (java.lang.reflect.Modifier.isStatic(f.getModifiers()))
                                continue;
                            try {
                                f.setAccessible(true);
                                Object v = f.get(couple);
                                if (v != null && !vals.contains(v))
                                    vals.add(v);
                            } catch (Exception ignored) {
                            }
                            if (vals.size() >= 2)
                                break;
                        }
                        c = c.getSuperclass();
                    }
                    if (vals.size() >= 2) {
                        nodeA = vals.get(0);
                        nodeB = vals.get(1);
                    }
                }

                if (nodeA != null && nodeB != null) {
                    routeNextHop.put(nodeA, nodeB);
                }
            }
        } catch (Exception ignored) {
            // Reflection failure - routeNextHop stays empty (BFS runs unrestricted
        }
    }

    // Invoke TrackEdge.getLength() via cached reflection.
    private double getEdgeLength(Object edge) {
        if (edge == null || getLengthMethod == null)
            return 0;
        try {
            return (double) getLengthMethod.invoke(edge);
        } catch (Exception e) {
            return 0;
        }
    }

    // Junction look-ahead: check whether the exit segment after a junction
    private boolean isJunctionExitClear(Object junctionNode,
            Object exitNode,
            Map<Object, Object> juncConns,
            IdentityHashMap<Object, EdgeOccupancy> edgeToTrain,
            IdentityHashMap<Object, TrainAIController> reverseEdgeMap) {

// Physical junction occupancy
        double[] juncXZ = getNodeXZ(junctionNode);
        if (juncXZ != null) {
            TrainAIManager juncMgr = TrainAIManager.getInstance();
            if (juncMgr != null) {
                for (TrainAIController other : juncMgr.getAllControllers()) {
                    if (other.trainId.equals(this.trainId)) continue;
                    if (isIgnoringDisputedTrain(other)) continue;
                    if (other.junctionYieldingToId != null && other.junctionYieldingToId.equals(this.trainId)) continue;
                    if (bypassingTrainId != null && other.trainId.equals(bypassingTrainId)) continue;
                    if (other.currentPosition == null) continue;
                    if (other.currentSpeed > 0.12) continue; // passing through at speed — ignore
                    int dy = Math.abs(currentPosition != null
                            ? currentPosition.getY() - other.currentPosition.getY() : 0);
                    if (dy > 10) continue;
                    double dx = other.currentPosition.getX() - juncXZ[0];
                    double dz = other.currentPosition.getZ() - juncXZ[1];
                    if (Math.sqrt(dx * dx + dz * dz) <= 2.5) {
                        return false; // stopped train is physically blocking the junction node
                    }
                }
            }
        }

// Exit edge occupancy
        Object exitEdge = juncConns.get(exitNode);
        if (exitEdge == null) return true; // no edge data — assume clear
        if (edgeToTrain.containsKey(exitEdge) || reverseEdgeMap.containsKey(exitEdge))
            return false;

// Second edge (if exit too short)
        double firstLen = getEdgeLength(exitEdge);
        if (firstLen >= trainLength) return true; // exit long enough — done

        Map<Object, Object> exitConns = invokeGetConnectionsFrom(exitNode);
        if (exitConns == null) return true;
        Object node2 = routeNextHop.get(exitNode);
        Object edge2 = (node2 != null) ? exitConns.get(node2) : null;
        if (edge2 == null && exitConns.size() == 1)
            edge2 = exitConns.values().iterator().next();
        if (edge2 != null && (edgeToTrain.containsKey(edge2) || reverseEdgeMap.containsKey(edge2)))
            return false; // second segment occupied and exit alone too short — would straddle

// Third edge (for long consists)
        double secondLen = (edge2 != null) ? getEdgeLength(edge2) : 0;
        if (firstLen + secondLen >= trainLength) return true; // two edges enough

        if (node2 != null && edge2 != null) {
            Map<Object, Object> conns2 = invokeGetConnectionsFrom(node2);
            if (conns2 != null) {
                Object node3 = routeNextHop.get(node2);
                Object edge3 = (node3 != null) ? conns2.get(node3) : null;
                if (edge3 == null && conns2.size() == 1)
                    edge3 = conns2.values().iterator().next();
                if (edge3 != null && (edgeToTrain.containsKey(edge3) || reverseEdgeMap.containsKey(edge3)))
                    return false; // third segment occupied — long consist can't clear
            }
        }

        return true;
    }

    // Invoke TrackGraph.getConnectionsFrom(node) via cached reflection.
    @SuppressWarnings("unchecked")
    private Map<Object, Object> invokeGetConnectionsFrom(Object node) {
        if (node == null || myGraph == null || getConnectionsFromMethod == null)
            return null;
        try {
            Object result = getConnectionsFromMethod.invoke(myGraph, node);
            if (result instanceof Map)
                return (Map<Object, Object>) result;
        } catch (Exception ignored) {
        }
        return null;
    }

    // Graph-walk forward scanner: walk edges from our leading
    private TrainAIController graphWalkScan(double maxDist) {
        graphDistanceToObstacle = -1;
        graphScanActive = false;
        graphScanRan = false;
        graphHitIsParkingZone = false;
        graphHitIsDeparting = false;
        graphFoundFreeDetour = false;
        graphJunctionNotEnoughSpace = false;
        graphJunctionYieldToId = null;
        // Save previous junction reservation - if BFS doesn't renew it, train
        long previousJuncKey = lastReservedJunctionKey;
        lastReservedJunctionKey = -1; // will be set again by BFS if still approaching

        if (myGraph == null || myLeadingEdge == null || myLeadingNode2 == null)
            return null;

        TrainAIManager manager = TrainAIManager.getInstance();
        if (manager == null)
            return null;

        initGraphWalkReflection();
        if (getLengthMethod == null || getConnectionsFromMethod == null)
            return null;

        graphScanRan = true; // BFS has valid data — its result is authoritative

// Use pre-built global scan maps from TrainAIManager (O(1) lookup).
        TrainScanMaps scanMaps = manager.getScanMaps();
        IdentityHashMap<Object, EdgeOccupancy> edgeToTrain = scanMaps.edgeToTrain;
        IdentityHashMap<Object, TrainAIController> reverseEdgeMap = scanMaps.reverseEdgeMap;
        IdentityHashMap<Object, TrainAIController> junctionApproachMap = scanMaps.junctionApproachMap;

        // hotfix: do NOT early-exit when maps are empty.

// check if another train is AHEAD on our own leading edge
        TrainAIController hit = filterBestFromOccupancy(edgeToTrain.get(myLeadingEdge));
        if (hit != null) {
            double posDiff = hit.myLeadingEdgePos - myLeadingEdgePos;
            // Old threshold: 0.5 blocks. That left a blindspot: trains on the SAME
            if (posDiff > -0.5) {
                graphDistanceToObstacle = Math.max(0, posDiff);
                graphScanActive = true;
                graphHitIsParkingZone = false; // sharing our current edge — not a dead-end
                // Departing train: same direction and faster -> gap is widening.
                graphHitIsDeparting = (posDiff > BUFFER_CLEARANCE)
                        && (hit.direction == this.direction)
                        && (hit.currentSpeed > this.currentSpeed + 0.05);
                return hit;
            }
        }

// head-on train on the REVERSE of our leading edge
        hit = filterGlobalHit(reverseEdgeMap.get(myLeadingEdge));
        if (hit != null) {
            double edgeLenHere = getEdgeLength(myLeadingEdge);
            // We're at myLeadingEdgePos from A. Hit is at hit.myLeadingEdgePos from
            double headOnDist = edgeLenHere - myLeadingEdgePos - hit.myLeadingEdgePos;
            // Threshold was 0.3 - that left a blindspot when trains got within 0.3
            if (headOnDist > -3.0) {
                graphDistanceToObstacle = Math.max(0, headOnDist);
                graphScanActive = true;
                graphHitIsParkingZone = false;
                graphHitIsDeparting = false; // head-on trains are never “departs”
                return hit;
            }
        }

// BFS walk forward from node2 through connected edges
        double edgeLen = getEdgeLength(myLeadingEdge);
        double remainingOnCurrent = Math.max(0, edgeLen - myLeadingEdgePos);

        ArrayDeque<Object[]> queue = new ArrayDeque<>();
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        visited.add(myLeadingEdge);
        // Track visited NODES to prevent BFS from walking backward.
        Set<Object> visitedNodes = Collections.newSetFromMap(new IdentityHashMap<>());
        visitedNodes.add(myLeadingNode1); // block backward walk from start
        // Entry format: {TrackNode node, double distanceSoFar, Object
        queue.add(new Object[] { myLeadingNode2, remainingOnCurrent, myLeadingEdge });

        // Converging-junction detection (nodeToConvTrain) was removed.

        TrainAIController closestHit = null;
        double closestDist = Double.MAX_VALUE;
        Object closestHitExitNode = null; // destination node of closest hit's edge (dead-end check)
        boolean closestHitIsReverse = false; // true when closestHit found via reverseEdgeMap (head-on)

        double maxReachDist = remainingOnCurrent; // track deepest BFS reach

        while (!queue.isEmpty()) {
            Object[] cur = queue.poll();
            Object node = cur[0];
            double dist = (double) cur[1];
            Object fromEdge = cur[2];

            if (dist > maxReachDist) maxReachDist = dist; // update deepest reach

            if (dist > maxDist)
                continue;

// Junction convergence check
            TrainAIController juncHit = filterGlobalHit(junctionApproachMap.get(node));
            if (juncHit != null) {
                Map<Object, Object> juncConns = invokeGetConnectionsFrom(node);
                boolean isRealJunction = juncConns != null && juncConns.size() >= 3;
// Skip if we already hold the reservation for this junction
                double[] jcXZ = getNodeXYZ(node);
                if (isRealJunction && jcXZ != null) {
                    long jcKey = JunctionReservationManager.packKey(jcXZ[0], jcXZ[1], jcXZ[2]);
                    if (jcKey == previousJuncKey || jcKey == lastReservedJunctionKey) {
                        isRealJunction = false; // we hold the reservation — skip converge
                    }
                }
                if (isRealJunction) {
                    // Cross-junction safety: at a crossroads, two trains can
                    Object myExit = routeNextHop.isEmpty() ? null : routeNextHop.get(node);
                    Object theirExit = juncHit.routeNextHop.isEmpty() ? null : juncHit.routeNextHop.get(node);
                    // different exit nodes -> non-conflicting routes
                    if (myExit != null && theirExit != null && myExit != theirExit)
                        continue;
                    // heading angle check - if nearly perpendicular, trains are
                    if (headingFromMovement && juncHit.headingFromMovement) {
                        double hdot = headingX * juncHit.headingX + headingZ * juncHit.headingZ;
                        // |dot| < 0.5 -> angle between 60° and 120° -> perpendicular crossing
                        if (Math.abs(hdot) < 0.5) {
                            // at 4+ connection junctions with different entry edges,
                            if (juncConns != null && juncConns.size() >= 4
                                    && myLeadingEdge != null && juncHit.myLeadingEdge != null
                                    && myLeadingEdge != juncHit.myLeadingEdge) {
                                continue; // perpendicular crossing — let both pass
                            }
                            // 3-way junction: perpendicular but might merge at exit.
                        }
                    }
                    // Priority check FIRST, then FCFS (distance) as tiebreaker
                    com.fizzylovely.railwayevolution.ai.priority.TrainPriorityRegistry prioReg =
                            com.fizzylovely.railwayevolution.ai.priority.TrainPriorityRegistry.getInstance();
                    com.fizzylovely.railwayevolution.ai.priority.TrainPriorityLevel myP =
                            prioReg.getEffectivePriority(this.trainId);
                    com.fizzylovely.railwayevolution.ai.priority.TrainPriorityLevel otherP =
                            prioReg.getEffectivePriority(juncHit.trainId);

                    double otherToJunc = Double.MAX_VALUE;
                    double[] jcXZ2 = getNodeXZ(node);
                    if (jcXZ2 != null && juncHit.currentPosition != null) {
                        double ojdx = juncHit.currentPosition.getX() - jcXZ2[0];
                        double ojdz = juncHit.currentPosition.getZ() - jcXZ2[1];
                        otherToJunc = Math.sqrt(ojdx * ojdx + ojdz * ojdz);
                    }

                    if (myP.dominates(otherP)) {
                        // WE dominate by priority - we DO NOT yield!
                        continue;
                    }
                    if (!otherP.dominates(myP)) {
                        // Equal priority: use distance tiebreak
                        boolean otherIsCloser = otherToJunc < dist - 2.0;
                        boolean tieRange = Math.abs(otherToJunc - dist) <= 2.0;
                        boolean weYieldOnTie = tieRange && trainId.compareTo(juncHit.trainId) < 0;
                        if (!otherIsCloser && !weYieldOnTie) {
                            // WE have priority by distance - don't treat converging train as
                            continue;
                        }
                    }
                    if (dist < closestDist && dist <= maxDist) {
                        closestDist = dist;
                        closestHit = juncHit;
                        closestHitExitNode = node;
                        closestHitIsReverse = false; // converging — treat as same-direction obstacle
                        CreateRailwayMod.aiDebug(
                                "[AI] Train {} junction-converge yield to {} at node (dist={}b, otherDist={}b)",
                                shortId,
                                juncHit.shortId, (int) dist, (int) otherToJunc);
                    }
                }
            }

            Map<Object, Object> connections = invokeGetConnectionsFrom(node);
            if (connections == null)
                continue;

// Junction look-ahead () - "First come, first served"
            if (connections != null && connections.size() >= 3) {
                double[] jXZ = getNodeXYZ(node);

// Compute braking distance for dynamic ranges
                double decelForJunc = getDecelRate();
                double juncBrakeDist = (currentSpeed * currentSpeed) / (2.0 * decelForJunc) + 3.0;
                juncBrakeDist = Math.min(Math.max(8.0, juncBrakeDist), 18.0);

// Junction Reservation Mutex
                boolean signalProtected = createWaitingForSignal && createDistToSignal < dist + 10;
                if (!graphJunctionNotEnoughSpace && jXZ != null
                        && dist <= juncBrakeDist && !signalProtected) {
                    long juncKey = JunctionReservationManager.packKey(jXZ[0], jXZ[1], jXZ[2]);
                    long tick = lastKnownLevel != null ? lastKnownLevel.getGameTime() : 0;

                    // RNSA Layer 3 (Safety Validation): Verify junction is physically clear
                    boolean physicallyClear = com.fizzylovely.railwayevolution.rnsa.roe.RailOccupancyEngine.getInstance()
                            .isPhysicallyClear(juncKey, trainId);
                    if (physicallyClear) {
                        TrainAIManager mgr = TrainAIManager.getInstance();
                        if (mgr != null) {
                            for (TrainAIController other : mgr.getAllControllers()) {
                                if (other == this || other.trainId.equals(this.trainId)) continue;
                                Vec3 otherPos = other.precisePosition;
                                if (otherPos == null) continue;
                                double dx = otherPos.x - jXZ[0];
                                double dy = otherPos.y - jXZ[1];
                                double dz = otherPos.z - jXZ[2];
                                double clearRadius = 6.0 + Math.max(0, other.trainLength) * 0.5;
                                if (dx * dx + dy * dy + dz * dz <= clearRadius * clearRadius) {
                                    physicallyClear = false;
                                    break;
                                }
                            }
                        }
                    }

                    // RNSA Layer 2 (4D Space-Time Slot Projection)
                    byte rnsaPrio = (byte) com.fizzylovely.railwayevolution.ai.priority.TrainPriorityRegistry.getInstance()
                            .getEffectivePriority(trainId).value;
                    com.fizzylovely.railwayevolution.rnsa.dispatcher.SpacetimeSlot slot =
                            com.fizzylovely.railwayevolution.rnsa.prediction.TrajectoryPredictor.predictJunctionSlot(
                                    trainId, rnsaPrio, currentSpeed, maxSpeed, maxSpeed,
                                    createAcceleration, decelForJunc, dist, 8.0, trainLength, tick, juncKey, playerControlled
                            );
                    com.fizzylovely.railwayevolution.rnsa.dispatcher.SpacetimeLedger.ReservationResult rnsaRes =
                            com.fizzylovely.railwayevolution.rnsa.dispatcher.SpacetimeLedger.getInstance().requestSlot(
                                    juncKey, trainId, rnsaPrio, slot.startTick(), slot.endTick(), -1.0, -1.0
                            );

                    JunctionReservationManager.ReserveResult result =
                            JunctionReservationManager.getInstance()
                                    .tryReserve(juncKey, trainId, tick, dist);

                    if (!physicallyClear || rnsaRes == com.fizzylovely.railwayevolution.rnsa.dispatcher.SpacetimeLedger.ReservationResult.WAIT_BEFORE_RESOURCE || !result.isGranted) {
                        graphJunctionNotEnoughSpace = true;
                        UUID winner = result.ghostPassTarget; // the train that has priority
                        if (winner == null) {
                            winner = JunctionReservationManager.getInstance().getHolder(juncKey, tick);
                            if (trainId.equals(winner)) winner = null;
                        }
                        if (winner != null) {
                            // We (B) lost the junction to A (winner).
                            junctionYieldingToId = winner;
                            junctionYieldingSince = tick;
                            TrainAIManager winMgr = TrainAIManager.getInstance();
                            if (winMgr != null) {
                                TrainAIController winCtrl = winMgr.getController(winner);
                                if (winCtrl != null) {
                                    winCtrl.setBypassIgnore(this.trainId, tick + 200);
                                }
                            }
                            CreateRailwayMod.aiDebug(
                                    "[Junction] {} yields to {} (myDist={:.1f}b) — passer will ghost-skip us",
                                    shortId,
                                    winner.toString().substring(0, 8), dist);
                        }
                    } else {
                        // We got the reservation - we are the PASSER.
                        lastReservedJunctionKey = juncKey;
                        if (result.ghostPassTarget != null) {
                            setBypassIgnore(result.ghostPassTarget, tick + 200);
                        }
                    }
                }


                // exit path occupied?
                boolean weHoldReservation = (lastReservedJunctionKey != -1 && jXZ != null
                        && lastReservedJunctionKey == JunctionReservationManager.packKey(jXZ[0], jXZ[1], jXZ[2]));
                if (!weHoldReservation && !graphJunctionNotEnoughSpace && !routeNextHop.isEmpty()
                        && dist <= juncBrakeDist) {
                    Object exitNode = routeNextHop.get(node);
                    if (exitNode != null) {
                        boolean enough = isJunctionExitClear(node, exitNode, connections,
                                edgeToTrain, reverseEdgeMap);
                        if (!enough) {
                            graphJunctionNotEnoughSpace = true;
                            CreateRailwayMod.aiDebug(
                                    "[AI] Train {} junction exit blocked (dist={}b)",
                                    shortId, (int) dist);
                        }
                    }
                }

// stopped train physically inside junction
                boolean weHoldThisJunc = (lastReservedJunctionKey != -1 && jXZ != null
                        && lastReservedJunctionKey == JunctionReservationManager.packKey(jXZ[0], jXZ[1], jXZ[2]));
                if (!graphJunctionNotEnoughSpace && !weHoldThisJunc && jXZ != null
                        && dist <= juncBrakeDist && currentPosition != null) {
                    TrainAIManager jMgr = TrainAIManager.getInstance();
                    if (jMgr != null) {
                        for (TrainAIController other : jMgr.getAllControllers()) {
                            if (other.trainId.equals(this.trainId)) continue;
                            if (isIgnoringDisputedTrain(other)) continue;
                            if (bypassingTrainId != null && other.trainId.equals(bypassingTrainId)) continue;
                            if (other.junctionYieldingToId != null
                                    && other.junctionYieldingToId.equals(this.trainId)) continue;
                            if (other.currentPosition == null) continue;
                            if (myGraph != null && other.myGraph != null && myGraph != other.myGraph) continue;
// skip trains moving at speed - they'll clear in 1-2 ticks
                            if (other.currentSpeed > 0.12) continue;
                            int dyo = Math.abs(currentPosition.getY() - other.currentPosition.getY());
                            if (dyo > 6) continue;

                            double ddx = other.currentPosition.getX() - jXZ[0];
                            double ddz = other.currentPosition.getZ() - jXZ[1];
                            double otherDistToJunc = Math.sqrt(ddx * ddx + ddz * ddz);

                            // Block if a STOPPED train is physically inside junction (≤ 4 blocks)
                            if (otherDistToJunc <= 4.0) {
                                graphJunctionNotEnoughSpace = true;
                                CreateRailwayMod.aiDebug(
                                        "[AI] Train {} junction occupied by stopped {} (d={}b, spd={})",
                                        shortId,
                                        other.shortId,
                                        (int) otherDistToJunc,
                                        String.format("%.2f", other.currentSpeed));
                                break;
                            }
                        }
                    }
                }
            }

            for (Map.Entry<Object, Object> entry : connections.entrySet()) {
                Object nextNode = entry.getKey();
                Object nextEdge = entry.getValue();

                // Skip the edge we came from and already-visited edges
                if (nextEdge == fromEdge)
                    continue;
                if (!visited.add(nextEdge))
                    continue;
                // Skip already-visited nodes - prevents backward walks via reverse edges
                if (!visitedNodes.add(nextNode))
                    continue;

// Route-path filter (SIDE_TRACK elimination)
                if (!routeNextHop.isEmpty()) {
                    Object expectedNext = routeNextHop.get(node);
                    if (expectedNext != null && nextNode != expectedNext) {
// Proactive detour detection
                        if (!edgeToTrain.containsKey(nextEdge)
                                && !reverseEdgeMap.containsKey(nextEdge)) {
                            // Dead-end guard (): only flag as a viable detour if
                            Map<Object, Object> branchNodeConns = invokeGetConnectionsFrom(nextNode);
                            if (branchNodeConns != null && branchNodeConns.size() >= 2) {
                                graphFoundFreeDetour = true;
                            }
                        }
                        continue; // off-route branch — skip train detection AND walking
                    }
                }

                // Check if any train occupies this edge (same direction)
                hit = filterBestFromOccupancy(edgeToTrain.get(nextEdge));
                if (hit != null) {
                    // Distance = accumulated rail dist + target's position on this edge
                    double totalDist = dist + hit.myLeadingEdgePos;
                    if (totalDist < closestDist && totalDist <= maxDist) {
                        closestDist = totalDist;
                        closestHit = hit;
                        closestHitExitNode = nextNode;
                        closestHitIsReverse = false; // same-direction train
                    }
                    continue; // don't walk past an occupied edge
                }

                // Check for head-on (oncoming) train on the reverse of this edge.
                hit = filterGlobalHit(reverseEdgeMap.get(nextEdge));
                if (hit != null) {
                    double revEdgeLen = getEdgeLength(nextEdge);
                    // Oncoming: train is hit.myLeadingEdgePos from their start (nextNode
                    double totalDist = dist + (revEdgeLen - hit.myLeadingEdgePos);
                    if (totalDist < closestDist && totalDist <= maxDist) {
                        closestDist = totalDist;
                        closestHit = hit;
                        closestHitExitNode = nextNode;
                        closestHitIsReverse = true; // head-on — never a departing train
                    }
                    continue; // don't walk past an occupied edge
                }

                // Continue walking forward
                double nextLen = getEdgeLength(nextEdge);
                if (dist + nextLen <= maxDist) {
                    queue.add(new Object[] { nextNode, dist + nextLen, nextEdge });
                }
            }
        }

// Adaptive track-size scaling ()
        localTrackCapacity = maxReachDist;
        bufferScale = Math.max(0.3, Math.min(1.0, localTrackCapacity / 100.0));

// Junction reservation release (RNSA Layer 3 Safety Validation)
        if (previousJuncKey != -1 && previousJuncKey != lastReservedJunctionKey) {
            boolean tailCleared = com.fizzylovely.railwayevolution.rnsa.roe.RailOccupancyEngine.getInstance()
                    .isPhysicallyClear(previousJuncKey, trainId);
            if (tailCleared) {
                JunctionReservationManager.getInstance().release(previousJuncKey, trainId);
            } else {
                // Tail is still traversing the junction - extend reservation to prevent
                lastReservedJunctionKey = previousJuncKey;
            }
        }

        if (closestHit != null) {
            graphDistanceToObstacle = closestDist;
            graphScanActive = true;

// Dead-end / Parking Zone detection
            if (closestHitExitNode != null) {
                Map<Object, Object> beyond = invokeGetConnectionsFrom(closestHitExitNode);
                graphHitIsParkingZone = (beyond == null || beyond.isEmpty() || beyond.size() <= 1);
            }

// Departing train detection
            graphHitIsHeadOn = closestHitIsReverse;
            graphHitIsDeparting = !graphHitIsHeadOn
                    && (closestHit.direction == this.direction)
                    && (closestHit.currentSpeed > this.currentSpeed + 0.05);
        }
        return closestHit;
    }

    // Avoidance marker check - called after reverse completes.
    private boolean isBlockedEdgeStillOccupied(long currentTick) {
        if (blockedEdge == null && blockedByTrainId == null)
            return false;
        if (currentTick > avoidanceUntilTick) {
            // Avoidance marker expired - also clear bypass so the forward scan
            blockedEdge = null;
            blockedByTrainId = null;
            bypassingTrainId = null;
            bypassModeUntilTick = 0;
            return false;
        }
        // Check if the blocking train is still alive and on the same edge
        TrainAIManager manager = TrainAIManager.getInstance();
        if (manager == null)
            return false;
        if (blockedByTrainId != null) {
            TrainAIController blocker = manager.getController(blockedByTrainId);
            if (blocker != null && blocker.currentPosition != null) {
                // Only block re-entry if the blocker is STILL on the same exact edge
                if (blockedEdge != null
                        && (blockedEdge == blocker.myLeadingEdge || blockedEdge == blocker.myTrailingEdge)) {
                    return true;
                }
                // Blocker has left the blocked edge - fall through to clear below.
            }
        }
        // Blocker gone or moved away - clear all markers so forward scan is
        blockedEdge = null;
        blockedByTrainId = null;
        bypassingTrainId = null;
        bypassModeUntilTick = 0;
        return false;
    }

// Decision Handling

    // Handle a train detected ahead. Uses a 4-stage graduated braking curve
    private static final double BUFFER_CRITICAL = 8.0; // blocks — lockout zone (edge-to-edge)
    private static final double BUFFER_CLEARANCE = 12.0; // blocks — hysteresis resume threshold
    private static final double CONTEXTUAL_EARLY_BRAKE_DIST = 40.0; // blocks — early smoothStop when obstacle is stuck

    // Handle a train detected ahead - kinematic adaptive braking.
    private void handleObstacleDetected(double distance, TrainAIController obstacle, long currentTick) {
        double minStop = RailwayConfig.minimumStopDistance.get();
        double range = RailwayConfig.obstacleDetectionRange.get();

// Adaptive track-size scaling ()
        double scaledCritical = BUFFER_CRITICAL * bufferScale;
        double scaledMinStop = minStop * bufferScale;
        double scaledClearance = BUFFER_CLEARANCE * bufferScale;
        double scaledRange = range * bufferScale;

// Stage 0: CRITICAL
        if (distance <= scaledCritical) {
            forceStop();
            transitionTo(TrainState.WAIT_FOR_CLEARANCE, currentTick,
                    "kinematic_critical_d=" + String.format("%.1f", distance)
                    + "_scale=" + String.format("%.1f", bufferScale));
            return;
        }

// Stage 1: HARD STOP
        if (distance <= scaledMinStop) {
            forceStop();
            transitionTo(TrainState.YIELDING, currentTick,
                    "kinematic_hard_stop_d=" + (int) distance);
            return;
        }

// Predictive TTC check
        double obstacleSpeed = (obstacle.direction == this.direction)
                ? obstacle.currentSpeed
                : -obstacle.currentSpeed; // head-on: obstacle coming toward us
        double closingSpeed = this.currentSpeed - obstacleSpeed;
        if (closingSpeed > 0.01) {
            double ttcTicks = distance / closingSpeed;
            if (ttcTicks < CRITICAL_TTC_TICKS) {
                // TTC < 1.5 s - hard stop regardless of distance
                forceStop();
                transitionTo(TrainState.YIELDING, currentTick,
                        "ttc_brake_ttc=" + String.format("%.0f", ttcTicks) + "t");
                return;
            }
        }

// Stage 2: CONVOY FOLLOWING
        boolean sameDir = obstacle.direction == this.direction;
        boolean fastEnough = obstacle.currentSpeed > maxSpeed * 0.15; // not nearly stopped
        boolean gapOk = distance >= CONVOY_MIN_GAP && distance <= CONVOY_MAX_GAP;
        if (sameDir && fastEnough && gapOk
                && Math.abs(obstacle.currentSpeed - this.currentSpeed) < CONVOY_SPEED_MATCH * 3) {
            convoyFollowTicks++;
            if (convoyFollowTicks >= CONVOY_CONFIRM_TICKS) {
                convoyLeaderId = obstacle.trainId;
                convoyTargetSpeed = Math.max(0, obstacle.currentSpeed - 0.01); // slight underrun to keep gap
                applySpeedControl(convoyTargetSpeed);
                transitionTo(TrainState.ANALYZING_OBSTACLE, currentTick,
                        "convoy_following_d=" + (int) distance);
                return;
            }
        } else {
            convoyFollowTicks = 0;
            if (convoyLeaderId != null && convoyLeaderId.equals(obstacle.trainId)) {
                convoyLeaderId = null; // convoy broken
            }
        }

// Stage 3: Kinematic braking curve
        double vUs = this.currentSpeed;
        double vObs = sameDir ? Math.max(0, obstacle.currentSpeed) : 0;
        double dNeeded = (vUs * vUs - vObs * vObs) / (2.0 * getDecelRate());
        // Add safety margin = scaledMinStop (adapts to track size)
        double brakeTrigger = dNeeded + scaledMinStop;

        if (distance <= brakeTrigger) {
            // Compute target speed that would stop exactly at minStop gap
            double excess = Math.max(0, distance - scaledMinStop);
            double vTarget = Math.sqrt(Math.max(0, vObs * vObs + 2.0 * getDecelRate() * excess));
            vTarget = Math.min(vTarget, maxSpeed); // never exceed max

            if (vTarget < 0.03) {
                forceStop();
                transitionTo(TrainState.YIELDING, currentTick,
                        "kinematic_full_stop_d=" + (int) distance);
            } else {
                applySpeedControl(vTarget);
                transitionTo(TrainState.ANALYZING_OBSTACLE, currentTick,
                        "kinematic_brake_v=" + String.format("%.2f", vTarget)
                                + "_d=" + (int) distance);
            }
            return;
        }

// Stage 4: Far approaching - proportional slow-down
        double factor = Math.max(0.3, Math.min(1.0, (distance - brakeTrigger) / (scaledRange - brakeTrigger)));
        double targetSpd = maxSpeed * factor;
        applySpeedControl(targetSpd);
        transitionTo(TrainState.ANALYZING_OBSTACLE, currentTick,
                "kinematic_approach_f=" + String.format("%.2f", factor));
    }

    // Handle the case when no obstacle is detected - resume normal speed.
    private long resumedAtTick = -1;
    private static final int RESUME_RAMP_TICKS = 40; // 2 seconds of gradual acceleration

    private void handleNoObstacle(long currentTick) {
        if (currentState == TrainState.WAIT_FOR_CLEARANCE) {
            // minimum 30 ticks in WFC before any exit is allowed.
            long timeInState = currentTick - stateEnteredTick;
            if (timeInState < 30) {
                forceStop();
                return;
            }

            // rolling distance history check.
            if (wfcObstacleTrainId != null && (!graphScanRan || graphScanActive)) {
                TrainAIManager mgr = TrainAIManager.getInstance();
                if (mgr != null) {
                    TrainAIController lockedObstacle = mgr.getController(wfcObstacleTrainId);
                    if (lockedObstacle != null && lockedObstacle.currentPosition != null
                            && currentPosition != null) {
                        double physDist = distanceBetween(this, lockedObstacle);
                        wfcDistHistory[wfcDistIdx % wfcDistHistory.length] = physDist;
                        wfcDistIdx++;
                        // Require all history slots filled and ALL >= BUFFER_CLEARANCE
                        boolean allClear = true;
                        for (double d : wfcDistHistory) {
                            if (d < 0 || d < BUFFER_CLEARANCE * bufferScale) {
                                allClear = false;
                                break;
                            }
                        }
                        if (!allClear) {
                            forceStop();
                            return;
                        }
                    }
                }
            }

            // Only wait if the locked obstacle is head-on on the same single track
            if (wfcObstacleTrainId != null && graphHitIsHeadOn) {
                TrainAIManager mgrG4 = TrainAIManager.getInstance();
                if (mgrG4 != null) {
                    TrainAIController g4obs = mgrG4.getController(wfcObstacleTrainId);
                    if (g4obs != null && g4obs.getCurrentState() == TrainState.YIELDING) {
                        forceStop();
                        return;
                    }
                }
            }

            // All guards passed - safe to resume.
            Arrays.fill(wfcDistHistory, -1);
            wfcDistIdx = 0;
            convoyFollowTicks = 0;
            convoyLeaderId = null;
            junctionBlockedSinceTick = -1;
            resumedAtTick = currentTick;
            restoreThrottle();
            wakeCreateNavigation();
            transitionTo(TrainState.CRUISING, currentTick, "clearance_granted");
            totalWaitTicks = 0;
            // Сброс aging - препятствие убралось, едем
            com.fizzylovely.railwayevolution.ai.priority.TrainPriorityRegistry
                    .getInstance().resetAging(this.trainId);
            return;
        }

        if (currentState == TrainState.YIELDING || currentState == TrainState.ANALYZING_OBSTACLE
                || currentState == TrainState.TRAFFIC_JAM) {

            // Avoidance marker: if we just reversed from a jam and the blocking
            if (isBlockedEdgeStillOccupied(currentTick)) {
                forceStop();
                return;
            }

            // Path is clear - reset convoy tracking and resume.
            convoyFollowTicks = 0;
            convoyLeaderId = null;
            junctionBlockedSinceTick = -1;
            resumedAtTick = currentTick;
            restoreThrottle();
            wakeCreateNavigation();
            transitionTo(TrainState.CRUISING, currentTick, "path_clear_resuming");
            totalWaitTicks = 0;
            // Сброс aging - путь открыт, поезд возобновляет движение
            com.fizzylovely.railwayevolution.ai.priority.TrainPriorityRegistry
                    .getInstance().resetAging(this.trainId);
        }

        if (currentState == TrainState.CRUISING) {
            // Adaptive speed profiling for short tracks / blocks:
            if (localTrackCapacity > 2.0 && localTrackCapacity < 45.0 && !playerControlled) {
                double safeCruise = Math.sqrt(Math.max(0, 2.0 * 0.018 * (localTrackCapacity - 4.0)));
                safeCruise = Math.min(maxSpeed, Math.max(0.25, safeCruise));
                if (currentSpeed > safeCruise) {
                    applySpeedControl(safeCruise);
                } else if (targetSpeedField != null) {
                    try {
                        double sign = direction ? 1.0 : -1.0;
                        targetSpeedField.setDouble(createTrainRef, sign * safeCruise);
                        if (throttleField != null) {
                            throttleField.setDouble(createTrainRef, Math.min(1.0, safeCruise / Math.max(0.1, maxSpeed)));
                        }
                    } catch (Exception ignored) {}
                }
            } else {
                // Clear track / world load safety:
                if (throttleField != null) {
                    try {
                        double th = throttleField.getDouble(createTrainRef);
                        if (th < 0.99) {
                            restoreThrottle();
                        }
                    } catch (Exception ignored) {}
                }
            }
            // If stationary with active schedule but paused/stuck, restore throttle
            if (currentSpeed < 0.02) {
                restoreThrottle();
                wakeCreateNavigation();
            }
        }

// Stuck CRUISING recovery
        if (currentState == TrainState.CRUISING
                && currentSpeed < 0.02
                && distToDestination > 2.0
                && (currentTick - stateEnteredTick) > STUCK_CRUISING_REROUTE_TICKS) {
            // Exponential backoff: 200 -> 400 -> 800 -> 1600 ticks between retries.
            long stuckCooldown = (long) REROUTE_COOLDOWN_TICKS << Math.min(3, stuckCruisingRetries);
            if (lastRerouteTick < 0 || (currentTick - lastRerouteTick) > stuckCooldown) {
                if (lastStuckCruisingPos != null && currentPosition != null
                        && distanceBetweenPos(currentPosition, lastStuckCruisingPos) < 1.0) {
                    stuckCruisingRetries++; // still stuck in same spot — back off longer
                } else {
                    stuckCruisingRetries = 0; // moved → fresh start
                }
                lastRerouteTick = currentTick;
                lastStuckCruisingPos = currentPosition;
                restoreThrottle();
                wakeCreateNavigation();
                if (stuckCruisingRetries >= 2) {
                    cancelCreateNavigation();
                }
                CreateRailwayMod.aiLog("[AI] Train {} stuck-CRUISING nav retry #{} (dist={}b, cd={}t)",
                        shortId, stuckCruisingRetries,
                        String.format("%.1f", distToDestination), stuckCooldown);

                // After 2+ failed wake attempts: if space behind exists, escalate to
                if (stuckCruisingRetries >= 2 && spaceAvailableBehind
                        && RailwayConfig.reverseManeuverEnabled.get()) {
                    CreateRailwayMod.aiLog(
                            "[AI] Train {} stuck-CRUISING {} retries → escalating to YIELDING for reversal",
                            shortId, stuckCruisingRetries);
                    forceStop();
                    stuckCruisingRetries = 0;
                    lastStuckCruisingPos = null;
                    totalWaitTicks = 0;
                    transitionTo(TrainState.YIELDING, currentTick, "stuck_cruising_escalate_reverse");
                }
            }
        }
    }

    // Soft-resume ramp: for RESUME_RAMP_TICKS after resuming from a stop,
    private void applyResumeRamp(long currentTick) {
        if (resumedAtTick <= 0)
            return;
        long elapsed = currentTick - resumedAtTick;
        if (elapsed >= RESUME_RAMP_TICKS) {
            resumedAtTick = -1;
            return;
        }
        // Kinematic ramp: v = sqrt(2 * a * d_elapsed) where d_elapsed = elapsed
        double rampFactor = 0.1 + 0.9 * ((double) (elapsed + 1) / RESUME_RAMP_TICKS);
        double rampSpeed = maxSpeed * rampFactor;
        if (currentSpeed < rampSpeed) {
            applySpeedControl(rampSpeed);
        }
    }

    // Restore Create's throttle multiplier to 1.0 and targetSpeed so
    private void restoreThrottle() {
        if (createTrainRef == null)
            return;
        try {
            if (throttleField != null) {
                throttleField.setDouble(createTrainRef, 1.0);
            }
            if (targetSpeedField != null && maxSpeed > 0.01) {
                double sign = direction ? 1.0 : -1.0;
                double curTarget = targetSpeedField.getDouble(createTrainRef);
                if (Math.abs(curTarget) < 0.01) {
                    targetSpeedField.setDouble(createTrainRef, sign * maxSpeed);
                }
            }
        } catch (Exception e) {
            CreateRailwayMod.LOGGER.error("Reflection/Runtime error in TrainAIController: ", e);
        }
    }

    // : Get the actual deceleration rate - uses Create's acceleration() if
    private double getDecelRate() {
        return createAcceleration > 0.001 ? createAcceleration : DECEL_RATE;
    }

    // Public force-release: clears ALL AI stop locks and resumes the train.
    public void forceRelease(long currentTick, String reason) {
        // Clear WFC hysteresis
        Arrays.fill(wfcDistHistory, -1);
        wfcDistIdx = 0;
        wfcObstacleTrainId = null;
        // Clear junction locks
        junctionBlockedSinceTick = -1;
        junctionEntryBlocked = false;
        junctionEntryBlockedSince = -1;
        junctionYieldingToId = null;
        junctionYieldingSince = -1;
        // Clear obstacle tracking
        obstacleTrainId = null;
        obstaclePosition = null;
        graphScanActive = false;
        // Clear wait counters
        totalWaitTicks = 0;
        convoyFollowTicks = 0;
        convoyLeaderId = null;
        // Restore Create's throttle and restart navigation
        restoreThrottle();
        wakeCreateNavigation();
        transitionTo(TrainState.CRUISING, currentTick, "force_release:" + reason);
        CreateRailwayMod.aiLog("[AI] Train {} force-released ({})",
                shortId, reason);
    }

    // Clears AI wait/yield locks, restores throttle, clears Create blocked
    public void unstuckTrain(long currentTick) {
        forceRelease(currentTick, "command_unstuck");
        if (createTrainRef != null) {
            try {
                com.fizzylovely.railwayevolution.tracklayer.TrackLayerMixinHelper.forceClearBlocked(createTrainRef);
            } catch (NoClassDefFoundError ignored) {}
        }
    }

// Speed Control

    // Force the train to stop completely by setting both speed and
    private void forceStop() {
        if (createTrainRef == null)
            return;
        try {
            // Set throttle=0 first so Navigation.tick() computes topSpeed=0
            if (throttleField != null) {
                throttleField.setDouble(createTrainRef, 0.0);
            }
            // Zero the actual speed
            if (speedField != null) {
                speedField.setDouble(createTrainRef, 0.0);
            }
// ALSO zero targetSpeed so Create's approachTargetSpeed() doesn't
            if (targetSpeedField != null) {
                targetSpeedField.setDouble(createTrainRef, 0.0);
            }
        } catch (Exception e) {
            CreateRailwayMod.LOGGER.error("Reflection/Runtime error in TrainAIController: ", e);
        }
    }

    // Smooth micro-braking stop: reduces speed by 50% per tick instead of
    private void smoothStop() {
        if (createTrainRef == null)
            return;

        if (currentSpeed < 0.05) {
            forceStop();
            return;
        }

        // Reduce to 50% of current speed each tick - steep exponential decay
        double reduced = currentSpeed * 0.5;
        if (reduced < 0.05) {
            forceStop();
        } else {
            applySpeedControl(reduced);
            // Also zero the throttle so Navigation doesn't fight the deceleration
            try {
                if (throttleField != null) {
                    throttleField.setDouble(createTrainRef, 0.0);
                }
            } catch (Exception ignored) {
            }
        }
    }

    // Apply a specific speed to the train (for gradual deceleration).
    private void applySpeedControl(double desiredSpeed) {
        if (createTrainRef == null)
            return;
        try {
            double sign = direction ? 1.0 : -1.0;

            // Set throttle so Create's Navigation cannot accelerate beyond this
            if (throttleField != null) {
                double throttle = maxSpeed > 0.01 ? Math.min(1.0, desiredSpeed / maxSpeed) : 0.0;
                throttleField.setDouble(createTrainRef, throttle);
            }

            // Set the target speed so Create knows our desired cruise speed.
            if (targetSpeedField != null) {
                targetSpeedField.setDouble(createTrainRef, sign * desiredSpeed);
            }

            // Only force the raw speed field DOWNWARD (braking).
            if (desiredSpeed < this.currentSpeed && speedField != null) {
                speedField.setDouble(createTrainRef, sign * desiredSpeed);
            }
        } catch (Exception e) {
            CreateRailwayMod.LOGGER.error("Reflection/Runtime error in TrainAIController: ", e);
        }
    }

// Reverse Maneuver

    // Apply reverse (negative) speed to the train via reflection.
    private void applyReverseSpeed() {
        if (createTrainRef == null)
            return;
        try {
            // Restore throttle so Create's physics uses our negative speed target.
            if (throttleField != null) {
                throttleField.setDouble(createTrainRef, 1.0);
            }
            double reverseSpd = RailwayConfig.reverseSpeed.get();
            if (speedField != null) {
                speedField.setDouble(createTrainRef, -reverseSpd);
            }
            if (targetSpeedField != null) {
                targetSpeedField.setDouble(createTrainRef, -reverseSpd);
            }
        } catch (Exception e) {
            CreateRailwayMod.LOGGER.error("Reflection/Runtime error in TrainAIController: ", e);
        }
    }

    // Smart Junction Re-routing.
    private void trySmartJunctionReroute(long currentTick) {
        // wait REROUTE_WAIT_TICKS before attempting anything
        if (junctionBlockedSinceTick < 0) {
            junctionBlockedSinceTick = currentTick;
            return;
        }
        long waitedTicks = currentTick - junctionBlockedSinceTick;
        if (waitedTicks < REROUTE_WAIT_TICKS)
            return;

        // Hysteresis: respect cooldown between reroute attempts
        if (lastRerouteTick >= 0 && (currentTick - lastRerouteTick) < REROUTE_COOLDOWN_TICKS)
            return;

        // Need graph data to inspect junction topology
        if (myGraph == null || myLeadingNode2 == null) {
            // No graph data yet - fall back to blind navigation cancel after long
            if (waitedTicks >= REROUTE_WAIT_TICKS * 2) {
                lastRerouteTick = currentTick;
                cancelCreateNavigation();
                CreateRailwayMod.aiLog("[AI] Train {} no graph data, blind reroute after {}t",
                        shortId, waitedTicks);
            }
            return;
        }

        initGraphWalkReflection();
        if (getConnectionsFromMethod == null)
            return;

        // Build set of edges occupied by OTHER trains (identity-based)
        Set<Object> occupiedEdges = Collections.newSetFromMap(new IdentityHashMap<>());
        TrainAIManager manager = TrainAIManager.getInstance();
        if (manager != null) {
            for (TrainAIController other : manager.getAllControllers()) {
                if (other.trainId.equals(this.trainId))
                    continue;
                if (other.myLeadingEdge != null)
                    occupiedEdges.add(other.myLeadingEdge);
                if (other.myTrailingEdge != null)
                    occupiedEdges.add(other.myTrailingEdge);
            }
        }

        // Get all forward edges from our leading node
        Map<Object, Object> connections = invokeGetConnectionsFrom(myLeadingNode2);
        if (connections == null || connections.isEmpty())
            return;

        // Skip the edge we're currently on (myLeadingEdge) to avoid counting
        int freeCount = 0;
        int blockedCount = 0;
        for (Map.Entry<Object, Object> entry : connections.entrySet()) {
            Object edge = entry.getValue();
            if (edge == myLeadingEdge)
                continue; // skip reverse direction
            if (occupiedEdges.contains(edge)) {
                blockedCount++;
            } else {
                freeCount++;
            }
        }

        // Only reroute when there genuinely IS a junction (≥2 forward edges)
        boolean hasJunction = (freeCount + blockedCount) >= 2;
        boolean hasFreeAlternative = freeCount > 0 && blockedCount > 0;

        if (hasJunction && hasFreeAlternative) {
            lastRerouteTick = currentTick;
            junctionBlockedSinceTick = currentTick; // reset wait timer
            cancelCreateNavigation();
            CreateRailwayMod.aiLog(
                    "[AI] Train {} smart-junction reroute: {}f/{}b fwd-edges, waited {}t",
                    shortId, freeCount, blockedCount, waitedTicks);
            // Transition to CRUISING so the train can actually move on the bypass
            totalWaitTicks = 0;
            restoreThrottle();
            transitionTo(TrainState.CRUISING, currentTick, "free_bypass_rerouted");
        } else if (!hasJunction && waitedTicks >= REROUTE_WAIT_TICKS * 3) {
            // Single-track section, no junction - try a plain reroute anyway after
            lastRerouteTick = currentTick;
            cancelCreateNavigation();
            CreateRailwayMod.aiLog(
                    "[AI] Train {} single-track reroute after {}t (no junction detected)",
                    shortId, waitedTicks);
        }
    }

    // Wake Create's navigation brain after a stop or deadlock.
    private void wakeCreateNavigation() {
        if (createTrainRef == null)
            return;
        try {
// Access ScheduleRuntime
            Field runtimeFieldLocal = findField(createTrainRef.getClass(), "runtime");
            if (runtimeFieldLocal == null)
                return;
            Object runtime = runtimeFieldLocal.get(createTrainRef);
            if (runtime == null)
                return;

            // Need a schedule present - no schedule = no automated navigation
            Field scheduleField = findField(runtime.getClass(), "schedule");
            if (scheduleField == null || scheduleField.get(runtime) == null)
                return;

            // Don't wake schedules that have truly completed (non-cyclic schedule
            Field completedField = findField(runtime.getClass(), "completed");
            if (completedField != null && (boolean) completedField.get(runtime))
                return;

// Unpause if the runtime is paused
            Field pausedField = findField(runtime.getClass(), "paused");
            boolean wasPaused = pausedField != null && (boolean) pausedField.get(runtime);
            if (wasPaused && pausedField != null) {
                pausedField.set(runtime, false);
                CreateRailwayMod.aiLog("[AI] Train {} runtime unpaused",
                        shortId);
            }

// Reset cooldown if runtime is stuck in cooldown
            boolean hasActiveNav = false;
            if (navigationField != null) {
                Object nav = navigationField.get(createTrainRef);
                if (nav != null) {
                    Field destField = findField(nav.getClass(), "destination");
                    hasActiveNav = destField != null && destField.get(nav) != null;
                }
            }

            if (!hasActiveNav) {
                // Not navigating - only reset cooldown if we're in PRE_TRANSIT.
                Field stateField = findField(runtime.getClass(), "state");
                if (stateField != null) {
                    Object currentStateEnum = stateField.get(runtime);
                    Object[] enumVals = stateField.getType().getEnumConstants();
                    // enumVals[0]=PRE_TRANSIT, enumVals[1]=IN_TRANSIT
                    if (enumVals != null && enumVals.length > 0 && currentStateEnum == enumVals[0]) {
                        Field cooldownField = findField(runtime.getClass(), "cooldown");
                        if (cooldownField != null)
                            cooldownField.set(runtime, 0);
                    }
                    // POST_TRANSIT: do nothing - let Create manage its own departure
                }
            }

        } catch (Exception e) {
            CreateRailwayMod.LOGGER.error("Reflection/Runtime error in TrainAIController: ", e);
        }
    }

    // Cancel Create's active navigation route and force a re-pathfind.
    void cancelCreateNavigation() {
        if (createTrainRef == null)
            return;
        try {
            if (navigationField != null) {
                Object nav = navigationField.get(createTrainRef);
                if (nav != null) {
                    Field destField = findField(nav.getClass(), "destination");
                    boolean hasActive = destField != null && destField.get(nav) != null;
                    if (hasActive) {
                        Method cancelMethod = findMethod(nav.getClass(), "cancelNavigation");
                        if (cancelMethod != null)
                            cancelMethod.invoke(nav);
                        CreateRailwayMod.aiLog("[AI] Train {} navigation cancelled for reroute",
                                shortId);
                    } else {
                        // Destination already null - clear stale path data
                        Field pathField = findField(nav.getClass(), "currentPath");
                        if (pathField != null) {
                            Object pathObj = pathField.get(nav);
                            if (pathObj instanceof java.util.List<?> list)
                                ((java.util.List<?>) list).clear();
                        }
                    }
                }
            }
        } catch (Exception e) {
            CreateRailwayMod.LOGGER.error("Reflection/Runtime error in TrainAIController: ", e);
        }
        // After cancelling, wake the runtime to re-pathfind
        wakeCreateNavigation();
    }

    // Clear bypass-ignore when the bypassed train is far enough away that
    private void clearBypassIfPassed() {
        if (bypassingTrainId == null || currentPosition == null)
            return;

        TrainAIManager manager = TrainAIManager.getInstance();
        if (manager == null)
            return;
        TrainAIController bypassed = manager.getController(bypassingTrainId);
        if (bypassed == null || bypassed.currentPosition == null) {
            CreateRailwayMod.aiLog("[AI] Train {} bypassed train disappeared, clearing bypass",
                    shortId);
            bypassingTrainId = null;
            return;
        }

        double dist = rawDistanceBetween(this, bypassed);
        double range = RailwayConfig.obstacleDetectionRange.get();

        // Only clear when the bypassed train is well outside scanner range
        if (dist > range + 15) {
            CreateRailwayMod.aiLog("[AI] Train {} far from bypassed train {} ({}b), clearing bypass",
                    shortId,
                    bypassingTrainId.toString().substring(0, 8), (int) dist);
            bypassingTrainId = null;
        }
    }

    // Scan behind the train (opposite of stored heading) for other trains.
    private TrainAIController scanBehindForObstacle() {
        if (currentPosition == null)
            return null;
        if (headingX == 0 && headingZ == 0)
            return null; // no heading yet — assume clear

        double range = RailwayConfig.obstacleDetectionRange.get();
        TrainAIManager manager = TrainAIManager.getInstance();
        if (manager == null)
            return null;

        for (TrainAIController other : manager.getAllControllers()) {
            if (other.trainId.equals(this.trainId))
                continue;
            if (other.currentPosition == null)
                continue;

            // During bypass mode, ignore the train we're going around
            if (bypassingTrainId != null && other.trainId.equals(bypassingTrainId))
                continue;

            // If the train behind is YIELDING/WFC/JAM specifically because of US
            if ((other.currentState == TrainState.YIELDING
                    || other.currentState == TrainState.WAIT_FOR_CLEARANCE
                    || other.currentState == TrainState.TRAFFIC_JAM)
                    && trainId.equals(other.obstacleTrainId))
                continue;

            double dist = distanceBetween(this, other);
            if (dist > range)
                continue;

            int dy = Math.abs(currentPosition.getY() - other.currentPosition.getY());
            if (dy > 10)
                continue;

            // Junction convergence guard: if both trains have different leading
            if (myLeadingNode2 != null && myLeadingNode2 == other.myLeadingNode2
                    && myLeadingEdge != null && other.myLeadingEdge != null
                    && myLeadingEdge != other.myLeadingEdge)
                continue;

            // Same-track check: TrackGraph primary, beam only when data is absent
            boolean sameTrack = isOnSameTrack(other);
            boolean useBeamFallback = !hasSufficientTrackData() || !other.hasSufficientTrackData();
            if (!sameTrack && !useBeamFallback)
                continue; // authoritative: different tracks
            if (!sameTrack && other.currentState == TrainState.TRAFFIC_JAM)
                continue;

            double toOtherX = other.currentPosition.getX() - currentPosition.getX();
            double toOtherZ = other.currentPosition.getZ() - currentPosition.getZ();
            double dot = toOtherX * headingX + toOtherZ * headingZ;
            // dot > 0.5 means the train is clearly IN FRONT of us - skip it.
            if (dot > 0.5)
                continue;

            if (!sameTrack) {
                // Beam fallback only when one train has no TrackGraph data
                double perpDist = Math.abs(toOtherX * headingZ - toOtherZ * headingX);
                if (perpDist > currentBeamTolerance)
                    continue;
            }

            return other;
        }
        return null;
    }

    // Handle the REVERSING state - the train is backing up to escape a
    private void handleReversing(long currentTick) {
        double backedUp = 0;
        if (reversingStartPosition != null && currentPosition != null) {
            backedUp = distanceBetweenPos(currentPosition, reversingStartPosition);
        }

// Stuck-REVERSING rescue (40 ticks ≈ 2 sec)
        if (backedUp < 0.5 && (currentTick - reversingStartTick) > 40) {
            CreateRailwayMod.aiWarn(
                    "[AI] Train {} stuck in REVERSING (moved {}b in {} ticks) — resetting navigation",
                    shortId,
                    String.format("%.2f", backedUp),
                    currentTick - reversingStartTick);
            cancelCreateNavigation();
            forceStop();
            totalWaitTicks = 0;
            transitionTo(TrainState.YIELDING, currentTick, "reversing_stuck_rescue");
            return;
        }
        if (backedUp >= RailwayConfig.reverseBackupDistance.get()) {
            CreateRailwayMod.aiLog("[AI] Train {} reverse complete ({}b), handing to navigation",
                    shortId, (int) backedUp);
            // Clear bypass immediately so the forward scan sees the original
            bypassingTrainId = null;
            bypassModeUntilTick = 0;
            cancelCreateNavigation();

            // Distance check: if the obstacle that caused the reversal is STILL on
            if (isBlockedEdgeStillOccupied(currentTick)) {
                CreateRailwayMod.aiLog("[AI] Train {} blocked edge still occupied after reverse, yielding",
                        shortId);
                forceStop();
                totalWaitTicks = 0;
                transitionTo(TrainState.YIELDING, currentTick, "post_reverse_blocked_edge");
                return;
            }

            transitionTo(TrainState.CRUISING, currentTick,
                    "reverse_complete_rerouting_dist=" + (int) backedUp);
            return;
        }

// Instant ultra-close safety scan (no heading requirement)
        if (currentPosition != null) {
            TrainAIManager ultraMgr = TrainAIManager.getInstance();
            if (ultraMgr != null) {
                for (TrainAIController ub : ultraMgr.getAllControllers()) {
                    if (ub.trainId.equals(this.trainId))
                        continue;
                    if (bypassingTrainId != null && ub.trainId.equals(bypassingTrainId))
                        continue;
                    if (ub.currentPosition == null)
                        continue;
                    if (Math.abs(currentPosition.getY() - ub.currentPosition.getY()) > 10)
                        continue;
                    double ubDist = distanceBetween(this, ub);
                    if (ubDist > BUFFER_CRITICAL * bufferScale)
                        continue; // only within 8 blocks (edge-to-edge)
                    // Skip a train that is clearly BEHIND the original forward heading
                    CreateRailwayMod.aiWarn(
                            "[AI] Train {} aborted reverse — {} within {}b (ultra-close safety)",
                            shortId,
                            ub.shortId,
                            String.format("%.1f", ubDist));
                    forceStop();
                    totalWaitTicks = 0;
                    transitionTo(TrainState.YIELDING, currentTick, "reverse_ultra_close_abort");
                    return;
                }
            }
        }

        // Heading-based scan (runs after heading has flipped, backedUp > 2

        // graphWalkScan cannot be used here: it walks from myLeadingEdge which
        if (backedUp > 2.0 && headingFromMovement && currentPosition != null) {
            TrainAIManager mgr = TrainAIManager.getInstance();
            if (mgr != null) {
                double range = RailwayConfig.obstacleDetectionRange.get();
                for (TrainAIController other : mgr.getAllControllers()) {
                    if (other.trainId.equals(this.trainId))
                        continue;
                    if (bypassingTrainId != null && other.trainId.equals(bypassingTrainId))
                        continue;
                    if (other.currentPosition == null)
                        continue;
                    double dist = distanceBetween(this, other);
                    if (dist > range)
                        continue;
                    int dy = Math.abs(currentPosition.getY() - other.currentPosition.getY());
                    if (dy > 10)
                        continue;
                    boolean sameTrack = isOnSameTrack(other);
                    boolean useFallback = !hasSufficientTrackData() || !other.hasSufficientTrackData();
                    if (!sameTrack && !useFallback)
                        continue;
                    if (!sameTrack && other.currentState == TrainState.TRAFFIC_JAM)
                        continue;
                    double toOtherX = other.currentPosition.getX() - currentPosition.getX();
                    double toOtherZ = other.currentPosition.getZ() - currentPosition.getZ();
                    double dot = toOtherX * headingX + toOtherZ * headingZ;
                    // dot > 0.3: train is within ~72° of our reverse movement direction
                    if (dot < 0.3)
                        continue;
                    if (!sameTrack) {
                        double perp = Math.abs(toOtherX * headingZ - toOtherZ * headingX);
                        if (perp > currentBeamTolerance)
                            continue;
                    }
                    CreateRailwayMod.aiLog("[AI] Train {} aborted reverse — {} in reverse path (heading scan)",
                            shortId,
                            other.shortId);
                    forceStop();
                    totalWaitTicks = 0;
                    transitionTo(TrainState.YIELDING, currentTick, "blocked_in_reverse_path");
                    return;
                }
            }
        }

        // Continue reversing
        applyReverseSpeed();
    }

    // Proactive VBS reservation - every tick stamp a 15-block "virtual
    private void proactiveReserve(long currentTick) {
        if (currentPosition == null)
            return;
        if (headingX == 0 && headingZ == 0)
            return;
        // Reserve segment from current pos to 15 blocks ahead
        BlockPos aheadPos = new BlockPos(
                (int) (currentPosition.getX() + headingX * 15),
                currentPosition.getY(),
                (int) (currentPosition.getZ() + headingZ * 15));
        VirtualBlockSystem.getInstance().tryReserve(
                dimensionId(), trainId, currentPosition, aheadPos, direction, currentTick);
    }

// State Machine

    private void transitionTo(TrainState newState, long currentTick, String reason) {
        if (newState == currentState)
            return;
        this.previousState = this.currentState;
        this.currentState = newState;
        this.stateEnteredTick = currentTick;

        // Track near-collision events
        if (newState == TrainState.WAIT_FOR_CLEARANCE && reason.startsWith("kinematic_critical")) {
            this.collisionAtTick = currentTick;
        }

        // WFC: lock obstacle for exit validation + reset distance history
        if (newState == TrainState.WAIT_FOR_CLEARANCE) {
            wfcObstacleTrainId = obstacleTrainId;
            Arrays.fill(wfcDistHistory, -1);
            wfcDistIdx = 0;
        } else {
            wfcObstacleTrainId = null;
        }

        // Leaving ANALYZING_OBSTACLE resets convoy counter so we don't carry
        if (previousState == TrainState.ANALYZING_OBSTACLE && newState != TrainState.ANALYZING_OBSTACLE) {
            if (convoyLeaderId != null && obstacleTrainId != null
                    && !convoyLeaderId.equals(obstacleTrainId)) {
                convoyFollowTicks = 0;
                convoyLeaderId = null;
            }
        }

// Priority / Pass-Signal: track starvation and grant / revoke tokens
        TrainAIManager prMgr = TrainAIManager.getInstance();
        if (prMgr != null) {
            if (newState == TrainState.YIELDING && obstacleTrainId != null) {
                // Entered YIELDING due to another train - increment starvation counter
                consecutiveYields++;
                if (yieldSessionStart < 0) yieldSessionStart = currentTick;
                if (consecutiveYields >= STARVATION_THRESHOLD) {
                    // We've yielded enough: earn priority right-of-way
                    long expiry = currentTick + PRIORITY_DURATION_TICKS;
                    prMgr.grantPriority(trainId, expiry);
                    CreateRailwayMod.aiLog(
                        "[AI] Train {} earned PRIORITY TOKEN (yielded {} times) – expires t+{}",
                        shortId, consecutiveYields, PRIORITY_DURATION_TICKS);
                }
            } else if (newState == TrainState.CRUISING) {
                // Resumed normally - revoke any token and reset counter
                if (consecutiveYields > 0) {
                    prMgr.revokePriority(trainId);
                    CreateRailwayMod.aiDebug(
                        "[AI] Train {} priority token revoked (resumed CRUISING after {} yields)",
                        shortId, consecutiveYields);
                    consecutiveYields = 0;
                    yieldSessionStart = -1;
                }
            }
        }

// Junction reservation & VBS release on stop/yielding states (deadlock
        if (newState == TrainState.YIELDING || newState == TrainState.WAIT_FOR_CLEARANCE
                || newState == TrainState.TRAFFIC_JAM) {
            if (lastReservedJunctionKey != -1) {
                JunctionReservationManager.getInstance().release(lastReservedJunctionKey, trainId);
                lastReservedJunctionKey = -1;
            }
            VirtualBlockSystem.getInstance().releaseAll(trainId);
        }

        CreateRailwayMod.aiLog("[AI] Train {} state: {} -> {} ({})",
                shortId,
                previousState, currentState, reason);

        // Broadcast state changes to nearby players in chat (if not silenced)
        if (!chatSilenced && currentPosition != null && lastKnownLevel != null) {
            String msg = String.format("§6[AI] §eTrain %s §f%s→%s §7(%s)",
                    shortId,
                    previousState, currentState, reason);
            broadcastToNearbyPlayers(lastKnownLevel, msg, 100);
        }
    }

// Reflection helpers

    static Field findField(Class<?> cls, String name) {
// Static cache lookup - O(1) after first call per class+field combo
        String cacheKey = cls.getName();
        ConcurrentHashMap<String, Field> classCache = FIELD_CACHE.computeIfAbsent(cacheKey,
                k -> new ConcurrentHashMap<>());
        Field cached = classCache.get(name);
        if (cached != null)
            return cached;
        // sentinel: "" stored when the field truly doesn't exist -> skip
        if (classCache.containsKey(name + "\0"))
            return null;

        // Check public fields first
        try {
            Field f = cls.getField(name);
            classCache.put(name, f);
            return f;
        } catch (NoSuchFieldException ignored) {
        }

        // Walk the class hierarchy checking declared fields
        Class<?> current = cls;
        while (current != null && current != Object.class) {
            try {
                Field f = current.getDeclaredField(name);
                f.setAccessible(true);
                classCache.put(name, f);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
            current = current.getSuperclass();
        }
        // Record miss so next call skips the walk
        classCache.put(name + "\0", null);
        return null;
    }

    static Method findMethod(Class<?> cls, String name, Class<?>... paramTypes) {
// Static cache lookup (keyed by name + param count to avoid ambiguity)
        String cacheKey = cls.getName();
        String methodKey = name + "/" + paramTypes.length;
        ConcurrentHashMap<String, Method> classCache = METHOD_CACHE.computeIfAbsent(cacheKey,
                k -> new ConcurrentHashMap<>());
        if (classCache.containsKey(methodKey + "\0"))
            return null; // cached miss
        Method cachedM = classCache.get(methodKey);
        if (cachedM != null)
            return cachedM;

        try {
            Method m = cls.getMethod(name, paramTypes);
            classCache.put(methodKey, m);
            return m;
        } catch (NoSuchMethodException ignored) {
        }

        Class<?> current = cls;
        while (current != null && current != Object.class) {
            try {
                Method m = current.getDeclaredMethod(name, paramTypes);
                m.setAccessible(true);
                classCache.put(methodKey, m);
                return m;
            } catch (NoSuchMethodException ignored) {
            }
            current = current.getSuperclass();
        }
        classCache.put(methodKey + "\0", null);
        return null;
    }

// Utility

    // Compute the EDGE-TO-EDGE gap between two trains (direction-aware).
    static double distanceBetween(TrainAIController a, TrainAIController b) {
        double centerDist;
        double ax, az, bx, bz;
        // Prefer precise Vec3 positions for sub-block accuracy
        if (a.precisePosition != null && b.precisePosition != null) {
            centerDist = a.precisePosition.distanceTo(b.precisePosition);
            ax = a.precisePosition.x; az = a.precisePosition.z;
            bx = b.precisePosition.x; bz = b.precisePosition.z;
        } else if (a.currentPosition == null || b.currentPosition == null) {
            return Double.MAX_VALUE;
        } else {
            double dx = a.currentPosition.getX() - b.currentPosition.getX();
            double dy = a.currentPosition.getY() - b.currentPosition.getY();
            double dz = a.currentPosition.getZ() - b.currentPosition.getZ();
            centerDist = Math.sqrt(dx * dx + dy * dy + dz * dz);
            ax = a.currentPosition.getX(); az = a.currentPosition.getZ();
            bx = b.currentPosition.getX(); bz = b.currentPosition.getZ();
        }

        // Direction vector from A to B
        double toX = bx - ax;
        double toZ = bz - az;
        double toLen = Math.sqrt(toX * toX + toZ * toZ);

        // If trains are on top of each other (< 0.5 blocks center distance)
        if (toLen < 0.5) return -1.0;

        toX /= toLen;
        toZ /= toLen;

        // Front overhang = half of one carriage (~3 blocks)
        double FRONT_HALF = 3.0;

        // Which end of A faces B?
        double dotA = (a.headingX != 0 || a.headingZ != 0)
                ? (toX * a.headingX + toZ * a.headingZ)
                : 1.0; // no heading → assume B is ahead
        double overA = dotA >= 0
                ? FRONT_HALF
                : Math.max(FRONT_HALF, a.trainLength - FRONT_HALF);

        // Which end of B faces A? (reverse direction: A is at -toX,-toZ from B)
        double dotB = (b.headingX != 0 || b.headingZ != 0)
                ? (-toX * b.headingX + -toZ * b.headingZ)
                : 1.0; // no heading → assume A is ahead of B
        double overB = dotB >= 0
                ? FRONT_HALF
                : Math.max(FRONT_HALF, b.trainLength - FRONT_HALF);

        return centerDist - overA - overB;
    }

    // Raw center-to-center distance (used by clearBypass and other
    private static double rawDistanceBetween(TrainAIController a, TrainAIController b) {
        if (a.precisePosition != null && b.precisePosition != null) {
            return a.precisePosition.distanceTo(b.precisePosition);
        }
        if (a.currentPosition == null || b.currentPosition == null)
            return Double.MAX_VALUE;
        double dx = a.currentPosition.getX() - b.currentPosition.getX();
        double dy = a.currentPosition.getY() - b.currentPosition.getY();
        double dz = a.currentPosition.getZ() - b.currentPosition.getZ();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static double distanceBetweenPos(BlockPos a, BlockPos b) {
        double dx = a.getX() - b.getX();
        double dy = a.getY() - b.getY();
        double dz = a.getZ() - b.getZ();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    // Send a chat message only to players wearing our AI Goggles within
    @SuppressWarnings("null")
    private void broadcastToNearbyPlayers(ServerLevel level, String message, double range) {
        if (currentPosition == null || level == null)
            return;
        double rangeSq = range * range;
        Component comp = Component.literal(message);
        for (ServerPlayer player : level.players()) {
            if (player.blockPosition().distSqr(currentPosition) <= rangeSq) {
                net.minecraft.world.item.ItemStack helmet = player.getInventory().armor.get(3);
                if (!helmet.isEmpty() && helmet.getItem() == ModItems.AI_GOGGLES.get()) {
                    player.sendSystemMessage(comp);
                }
            }
        }
    }

// Player Safety System ()

    // Scan for players standing on or near the tracks within the configured
    private ServerPlayer scanForPlayerOnTrack(ServerLevel level) {
        if (currentPosition == null || (headingX == 0 && headingZ == 0))
            return null;

        double range = RailwayConfig.playerDetectionRange.get();
        double safeDist = RailwayConfig.playerSafeDistanceFromRail.get();
        double rangeSq = range * range;

        ServerPlayer closest = null;
        double closestDistSq = Double.MAX_VALUE;

        for (ServerPlayer player : level.players()) {
            if (player.isSpectator() || !player.isAlive())
                continue;
            // Skip players riding any entity (train passengers, horses, etc.)
            if (player.isPassenger())
                continue;

            // Quick squared-distance pre-filter
            double dx = player.getX() - currentPosition.getX();
            double dz = player.getZ() - currentPosition.getZ();
            double distSq = dx * dx + dz * dz;
            if (distSq > rangeSq || distSq < 1.0)
                continue; // too far or riding the train

            // Height check - player must be at roughly the same level as the train
            double dy = Math.abs(player.getY() - currentPosition.getY());
            if (dy > 3)
                continue;

            // Directional check - player must be AHEAD of the train
            double dot = dx * headingX + dz * headingZ;
            if (dot < 0)
                continue; // behind us

            // Lateral check - player must be close to the track center line
            double perpDist = Math.abs(dx * headingZ - dz * headingX);
            if (perpDist > safeDist)
                continue; // player is far enough from the rail

            if (distSq < closestDistSq) {
                closest = player;
                closestDistSq = distSq;
            }
        }

        return closest;
    }

    // Handle player detected on tracks ahead.
    private void handlePlayerOnTrack(ServerPlayer player, double distance, long currentTick) {
        double emergencyStop = RailwayConfig.playerEmergencyStopDistance.get();
        int whistleWarningTicks = RailwayConfig.playerWhistleWarningTicks.get();

        // Always hard stop if critically close, regardless of whistle state
        if (distance <= emergencyStop) {
            forceStop();
            transitionTo(TrainState.WAIT_FOR_CLEARANCE, currentTick,
                    "player_emergency_stop_d=" + (int) distance);
            return;
        }

        // Check whistle (cached, re-scanned every 5 seconds)
        if (!whistleCached || currentTick > whistleCacheExpireTick) {
            hasWhistleBlock = detectWhistleOnTrain();
            whistleCached = true;
            whistleCacheExpireTick = currentTick + 100; // re-check every 5s
        }

        boolean samePlayer = player.getUUID().equals(warningPlayerUUID);

        if (hasWhistleBlock) {
// Whistle warning
            if (!samePlayer || playerWhistleStartTick < 0) {
                // Start new warning cycle for this player
                playerWhistleStartTick = currentTick;
                warningPlayerUUID = player.getUUID();
            }

            // Play whistle sound every second (20 ticks)
            if ((currentTick - playerWhistleStartTick) % 20 == 0) {
                playWhistleSound(player);
            }

            long warningElapsed = currentTick - playerWhistleStartTick;

            if (warningElapsed < whistleWarningTicks) {
                // Still in warning phase - approach slowly
                double approachSpeed = maxSpeed * 0.3;
                if (distance <= emergencyStop * 2) {
                    approachSpeed = maxSpeed * 0.1;
                }
                applySpeedControl(approachSpeed);
                transitionTo(TrainState.ANALYZING_OBSTACLE, currentTick,
                        "whistle_warning_d=" + (int) distance);
                return;
            }
            // Warning expired and player still on tracks - fall through to
        }

// Graduated emergency braking
        if (distance <= emergencyStop * 2) {
            // Very close - hard stop
            smoothStop();
            transitionTo(TrainState.YIELDING, currentTick,
                    "player_brake_close_d=" + (int) distance);
        } else if (distance <= emergencyStop * 4) {
            // Close - crawl
            applySpeedControl(maxSpeed * 0.2);
            transitionTo(TrainState.ANALYZING_OBSTACLE, currentTick,
                    "player_brake_mid_d=" + (int) distance);
        } else {
            // Detected at range - reduce to half speed
            applySpeedControl(maxSpeed * 0.5);
            transitionTo(TrainState.ANALYZING_OBSTACLE, currentTick,
                    "player_detected_d=" + (int) distance);
        }
    }

    // Detect if this train has a Steam Whistle, Horn, or Bell block mounted
    private boolean detectWhistleOnTrain() {
        if (createTrainRef == null || carriagesField == null)
            return false;
        try {
            List<?> carriages = (List<?>) carriagesField.get(createTrainRef);
            if (carriages == null)
                return false;

            for (Object carriage : carriages) {
                Method anyEntity = findMethod(carriage.getClass(), "anyAvailableEntity");
                if (anyEntity == null)
                    continue;
                Object entity = anyEntity.invoke(carriage);
                if (entity == null)
                    continue;

                // CarriageContraptionEntity -> getContraption()
                Method getContraption = findMethod(entity.getClass(), "getContraption");
                if (getContraption == null)
                    continue;
                Object contraption = getContraption.invoke(entity);
                if (contraption == null)
                    continue;

                // Contraption.blocks (field) or getBlocks() (method)
                Object blocksObj = null;
                Field blocksField = findField(contraption.getClass(), "blocks");
                if (blocksField != null)
                    blocksObj = blocksField.get(contraption);
                if (blocksObj == null) {
                    Method getBlocksM = findMethod(contraption.getClass(), "getBlocks");
                    if (getBlocksM != null)
                        blocksObj = getBlocksM.invoke(contraption);
                }

                if (blocksObj instanceof Map<?, ?> blocks) {
                    for (Object info : blocks.values()) {
                        // StructureBlockInfo.state() (record accessor) or field "state"
                        Object blockState = null;
                        Method stateMethod = findMethod(info.getClass(), "state");
                        if (stateMethod != null)
                            blockState = stateMethod.invoke(info);
                        if (blockState == null) {
                            Field stateF = findField(info.getClass(), "state");
                            if (stateF != null)
                                blockState = stateF.get(info);
                        }
                        if (blockState == null)
                            continue;

                        // BlockState.getBlock() -> Block
                        Method getBlock = findMethod(blockState.getClass(), "getBlock");
                        if (getBlock == null)
                            continue;
                        Object block = getBlock.invoke(blockState);
                        if (!(block instanceof net.minecraft.world.level.block.Block b))
                            continue;

                        var rl = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b);
                        if (rl != null) {
                            String path = rl.getPath();
                            if (path.contains("whistle") || path.contains("horn") || path.contains("bell")) {
                                return true;
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            CreateRailwayMod.LOGGER.error("Reflection/Runtime error in TrainAIController: ", e);
        }
        return false;
    }

    // Play a whistle/horn warning sound at the player's position.
    @SuppressWarnings("removal")
    private void playWhistleSound(ServerPlayer player) {
        if (lastKnownLevel == null || currentPosition == null)
            return;

        // Set train.honk = true so Create's own conductor/whistle contraption
        if (createTrainRef != null) {
            try {
                Field honkF = findField(createTrainRef.getClass(), "honk");
                if (honkF != null)
                    honkF.setBoolean(createTrainRef, true);
            } catch (Exception ignored) {
            }
        }

        // Play warning sound at the TRAIN position (not player position) so it
        net.minecraft.core.BlockPos trainPos = currentPosition;
        try {
            // Try all known Create whistle/horn sound names for 1.20.1
            String[] candidates = {
                    "create:block.steam_whistle.steam",
                    "create:block.steam_whistle.all",
                    "create:train_whistle_low",
                    "create:whistle_train_low"
            };
            for (String soundId : candidates) {
                java.util.Optional<net.minecraft.sounds.SoundEvent> evtOpt = net.minecraft.core.registries.BuiltInRegistries.SOUND_EVENT
                        .getOptional(
                                net.minecraft.resources.ResourceLocation.tryParse(soundId));
                if (evtOpt.isPresent()) {
                    lastKnownLevel.playSound(null, trainPos, evtOpt.get(),
                            net.minecraft.sounds.SoundSource.BLOCKS, 3.0f, 0.8f);
                    return;
                }
            }
            // Fallback: vanilla bell - always registered
            lastKnownLevel.playSound(null, trainPos,
                    net.minecraft.sounds.SoundEvents.BELL_BLOCK,
                    net.minecraft.sounds.SoundSource.BLOCKS, 3.0f, 0.5f);
        } catch (Exception e) {
            CreateRailwayMod.LOGGER.error("Reflection/Runtime error in TrainAIController: ", e);
        }
    }

    // Robust player detection - 3 independent layers so it works regardless
    private boolean detectPlayerRiding(ServerLevel level) {
        // Direct train manual flags
        if (createTrainRef != null) {
            Field manualF = findField(createTrainRef.getClass(), "manualTick");
            if (manualF != null) {
                try {
                    if (manualF.getBoolean(createTrainRef)) return true;
                } catch (Exception ignored) {}
            }
            Field bwDriver = findField(createTrainRef.getClass(), "backwardsDriver");
            if (bwDriver != null) {
                try {
                    Object driver = bwDriver.get(createTrainRef);
                    if (driver instanceof net.minecraft.world.entity.player.Player p && p.isAlive() && !p.isSpectator()) return true;
                } catch (Exception ignored) {}
            }
        }

        // carriages reflection (ControlsBlock controlling player, seats
        if (carriagesField != null && createTrainRef != null) {
            try {
                List<?> carriages = (List<?>) carriagesField.get(createTrainRef);
                if (carriages != null) {
                    for (Object carriage : carriages) {
                        for (String mName : new String[]{"anyAvailableEntity", "entity", "getEntity", "getContraptionEntity"}) {
                            Method anyEnt = findMethod(carriage.getClass(), mName);
                            if (anyEnt == null) continue;
                            try {
                                Object entityObj = anyEnt.invoke(carriage);
                                if (entityObj instanceof java.util.Optional<?> opt) {
                                    entityObj = opt.orElse(null);
                                }
                                if (entityObj instanceof net.minecraft.world.entity.Entity e) {
                                    if (checkContraptionEntityPlayer(e, level)) return true;
                                }
                            } catch (Exception ignored) {}
                            break;
                        }
                        try {
                            Field entField = findField(carriage.getClass(), "entity");
                            if (entField != null) {
                                Object entityObj = entField.get(carriage);
                                if (entityObj instanceof java.util.Optional<?> opt) {
                                    entityObj = opt.orElse(null);
                                }
                                if (entityObj instanceof net.minecraft.world.entity.Entity e) {
                                    if (checkContraptionEntityPlayer(e, level)) return true;
                                }
                            }
                        } catch (Exception ignored) {}
                    }
                }
            } catch (Exception ignored) {}
        }

        // ControlsServerHandler receivedInputs
        try {
            Class<?> cshClass = Class.forName("com.simibubi.create.content.contraptions.actors.trainControls.ControlsServerHandler");
            Field f = findField(cshClass, "receivedInputs");
            if (f != null) {
                Object wa = f.get(null);
                if (wa != null) {
                    Method getMap = findMethod(wa.getClass(), "get");
                    if (getMap != null) {
                        Map<?, ?> map = (Map<?, ?>) getMap.invoke(wa, level);
                        if (map != null && !map.isEmpty()) {
                            for (Object ctx : map.values()) {
                                if (ctx != null) {
                                    Field entityField = findField(ctx.getClass(), "entity");
                                    if (entityField != null) {
                                        Object ent = entityField.get(ctx);
                                        if (isEntityOfOurTrain(ent)) return true;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        // world entity scan - only OUR carriage entities
        if (currentPosition != null && createTrainRef != null) {
            net.minecraft.world.phys.AABB box = new net.minecraft.world.phys.AABB(
                    currentPosition.getX() - 6, currentPosition.getY() - 5, currentPosition.getZ() - 6,
                    currentPosition.getX() + 6, currentPosition.getY() + 5, currentPosition.getZ() + 6);
            try {
                List<net.minecraft.world.entity.Entity> near = level.getEntitiesOfClass(
                        net.minecraft.world.entity.Entity.class, box);
                for (net.minecraft.world.entity.Entity entity : near) {
                    String sn = entity.getClass().getSimpleName();
                    if (!sn.contains("Carriage") && !sn.contains("Contraption")) continue;
                    if (!isEntityOfOurTrain(entity)) continue;
                    if (checkContraptionEntityPlayer(entity, level)) return true;
                }
            } catch (Exception ignored) {}
        }
        return false;
    }

    private boolean checkContraptionEntityPlayer(net.minecraft.world.entity.Entity e, ServerLevel level) {
        // 1. ControlsBlock controlling player
        Method getCtrlPlayer = findMethod(e.getClass(), "getControllingPlayer");
        if (getCtrlPlayer != null) {
            try {
                Object opt = getCtrlPlayer.invoke(e);
                if (opt instanceof java.util.Optional<?> o && o.isPresent()) {
                    Object uuidObj = o.get();
                    if (uuidObj instanceof UUID u) {
                        net.minecraft.world.entity.player.Player p = level.getPlayerByUUID(u);
                        if (p != null && p.isAlive() && !p.isSpectator()) return true;
                    }
                }
            } catch (Exception ignored) {}
        }
        // 2. contraption seats
        Method getContraption = findMethod(e.getClass(), "getContraption");
        if (getContraption != null) {
            try {
                Object contraption = getContraption.invoke(e);
                if (contraption != null) {
                    Method getSeatMapping = findMethod(contraption.getClass(), "getSeatMapping");
                    if (getSeatMapping != null) {
                        Map<?, ?> seatMap = (Map<?, ?>) getSeatMapping.invoke(contraption);
                        if (seatMap != null) {
                            for (Object uidKey : seatMap.keySet()) {
                                if (uidKey instanceof UUID u) {
                                    net.minecraft.world.entity.player.Player p = level.getPlayerByUUID(u);
                                    if (p != null && p.isAlive() && !p.isSpectator()) return true;
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        // 3. Entity passengers
        for (net.minecraft.world.entity.Entity p : e.getPassengers()) {
            if (p instanceof net.minecraft.world.entity.player.Player player
                    && player.isAlive() && !player.isSpectator()) return true;
        }
        return false;
    }

    private boolean isEntityOfOurTrain(Object entity) {
        if (entity == null || carriagesField == null || createTrainRef == null) return false;
        try {
            List<?> carriages = (List<?>) carriagesField.get(createTrainRef);
            if (carriages != null) {
                for (Object c : carriages) {
                    for (String mName : new String[]{"anyAvailableEntity", "entity", "getEntity"}) {
                        Method m = findMethod(c.getClass(), mName);
                        if (m == null) continue;
                        Object eObj = m.invoke(c);
                        if (eObj instanceof java.util.Optional<?> opt) eObj = opt.orElse(null);
                        if (entity.equals(eObj)) return true;
                    }
                }
            }
        } catch (Exception ignored) {}
        return false;
    }



    // Distance from train to a player (prefers precise Vec3 position).

    private double distanceToPlayer(ServerPlayer player) {
        if (precisePosition != null) {
            return precisePosition.distanceTo(player.position());
        }
        if (currentPosition == null)
            return Double.MAX_VALUE;
        double dx = currentPosition.getX() + 0.5 - player.getX();
        double dy = currentPosition.getY() - player.getY();
        double dz = currentPosition.getZ() + 0.5 - player.getZ();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

// Getters

    public UUID getTrainId() {
        return trainId;
    }

    public TrainState getCurrentState() {
        return currentState;
    }

    public BlockPos getCurrentPosition() {
        return currentPosition;
    }

    public Vec3 getPrecisePosition() {
        return precisePosition;
    }

    public double getCurrentSpeed() {
        return currentSpeed;
    }

    public double getHeadingX() {
        return headingX;
    }

    public double getHeadingZ() {
        return headingZ;
    }

    public boolean isOnOppositeTrack() {
        return onOppositeTrack;
    }

    public boolean isEmergency() {
        return isEmergency;
    }

    public boolean isPlayerControlled() {
        return playerControlled;
    }

    public void setEmergency(boolean emergency) {
        this.isEmergency = emergency;
    }

    public void setPosition(BlockPos pos) {
        this.currentPosition = pos;
    }

// Control-panel API
    public boolean isChatSilenced() {
        return chatSilenced;
    }

    public void setChatSilenced(boolean v) {
        this.chatSilenced = v;
    }

    public boolean isAiEnabled() {
        return aiEnabled;
    }

    public void setAiEnabled(boolean v) {
        this.aiEnabled = v;
    }

    // Returns true for 60 s after a buffer-critical near-collision was
    public boolean hadRecentCollision(long currentTick) {
        return collisionAtTick > 0 && (currentTick - collisionAtTick) < 1200;
    }

    public void clearCollision() {
        this.collisionAtTick = -1;
    }

    public String getTrainDisplayName() {
        return trainDisplayName;
    }

    public void setTrainDisplayName(String n) {
        this.trainDisplayName = n == null ? "" : n;
    }

// TrackGraph Getters (for debug visualizer and external tools)
    public Set<UUID> getSignalGroups() {
        return Collections.unmodifiableSet(myOccupiedSignalGroups);
    }

    // TravellingPoint.edge of the leading carriage (object identity). Null
    public Object getLeadingEdge() {
        return myLeadingEdge;
    }

    // TravellingPoint.edge of the trailing carriage (object identity). Null
    public Object getTrailingEdge() {
        return myTrailingEdge;
    }

    // The TrackGraph this train belongs to. Null if not available.
    public Object getTrackGraph() {
        return myGraph;
    }

    // Current beam lateral tolerance - 1.1 on straight, 1.0 on curve.
    public double getCurrentBeamTolerance() {
        return currentBeamTolerance;
    }

    // Whether the leading edge is a curve (TrackEdge.isTurn()).
    public boolean isOnCurvedEdge() {
        return currentBeamTolerance <= BEAM_LATERAL_TOLERANCE_CURVE;
    }

    // Graph distance (blocks along rail) to the last detected obstacle. -1
    public double getGraphDistanceToObstacle() {
        return graphDistanceToObstacle;
    }

    // Whether the last obstacle detection was done via graph walk (true) or
    public boolean isGraphScanActive() {
        return graphScanActive;
    }

    // Leading edge hashCode for display - stable identifier for the current
    public int getLeadingEdgeHash() {
        return myLeadingEdge != null ? System.identityHashCode(myLeadingEdge) : 0;
    }

    // UUID of the train currently blocking this train (null if none).
    public UUID getObstacleTrainId() {
        return obstacleTrainId;
    }

    // Tell this train to ignore a specific other train for a fixed window.
    public void setBypassIgnore(UUID trainToIgnore, long untilTick) {
        this.bypassingTrainId = trainToIgnore;
        this.bypassModeUntilTick = untilTick;
        if (trainToIgnore != null) {
            this.junctionDisputeIgnoreMap.put(trainToIgnore, untilTick);
        }
    }

    public void addDisputeIgnore(UUID trainToIgnore, long untilTick) {
        if (trainToIgnore != null) {
            this.junctionDisputeIgnoreMap.put(trainToIgnore, untilTick);
        }
    }

    // Checks if this train should completely ignore another train (e.g
    public boolean isIgnoringDisputedTrain(UUID otherTrainId) {
        if (otherTrainId == null) return false;
        if (otherTrainId.equals(this.trainId)) return true;
        if (bypassingTrainId != null && bypassingTrainId.equals(otherTrainId)) return true;
        Long exp = junctionDisputeIgnoreMap.get(otherTrainId);
        if (exp != null) {
            long cur = lastKnownLevel != null ? lastKnownLevel.getGameTime() : 0;
            if (cur <= exp) return true;
            junctionDisputeIgnoreMap.remove(otherTrainId);
        }
        TrainAIManager mgr = TrainAIManager.getInstance();
        if (mgr != null) {
            TrainAIController otherCtrl = mgr.getController(otherTrainId);
            if (otherCtrl != null && otherCtrl.junctionYieldingToId != null && otherCtrl.junctionYieldingToId.equals(this.trainId)) {
                return true;
            }
        }
        return false;
    }

    public boolean isIgnoringDisputedTrain(TrainAIController otherCtrl) {
        if (otherCtrl == null) return false;
        if (otherCtrl.trainId.equals(this.trainId)) return true;
        if (bypassingTrainId != null && bypassingTrainId.equals(otherCtrl.trainId)) return true;
        if (otherCtrl.junctionYieldingToId != null && otherCtrl.junctionYieldingToId.equals(this.trainId)) return true;
        Long exp = junctionDisputeIgnoreMap.get(otherCtrl.trainId);
        if (exp != null) {
            long cur = lastKnownLevel != null ? lastKnownLevel.getGameTime() : 0;
            if (cur <= exp) return true;
            junctionDisputeIgnoreMap.remove(otherCtrl.trainId);
        }
        return false;
    }

    // True when BFS confirmed the obstacle is head-on (oncoming).
    public boolean isGraphHitHeadOn() {
        return graphHitIsHeadOn;
    }

    // True when this train is moving against the edge's natural node1->node2
    public boolean isWrongWay() {
        return isWrongWay;
    }

    // True when there is no train directly behind (safe to reverse).
    public boolean isSpaceAvailableBehind() {
        return spaceAvailableBehind;
    }

    // True when BFS found a free alternative branch while the primary route
    public boolean isGraphFoundFreeDetour() {
        return graphFoundFreeDetour;
    }

    // True when a junction ahead has insufficient exit space for the full
    public boolean isGraphJunctionNotEnoughSpace() {
        return graphJunctionNotEnoughSpace;
    }

    // The underlying Create Train object (for schedule programming etc.).
    public Object getCreateTrainRef() {
        return createTrainRef;
    }

// Getters for TrainAIManager.buildScanMaps()

    // Forward node (TravellingPoint.node2). May be null.
    public Object getLeadingNode2() { return myLeadingNode2; }

    // Pre-computed reverse edge (node2->node1). May be null.
    public Object getReverseLeadingEdge() { return myReverseLeadingEdge; }

    // Distance from leading position to forward node (node2).
    public double getDistanceToLeadingNode2() {
        if (myLeadingEdge == null) return Double.MAX_VALUE;
        double edgeLen = getEdgeLength(myLeadingEdge);
        return Math.max(0, edgeLen - myLeadingEdgePos);
    }

    // Filter a global-map hit: returns null if the hit should be ignored
    private TrainAIController filterGlobalHit(TrainAIController hit) {
        if (hit == null) return null;
        if (hit.trainId.equals(this.trainId)) return null;
        if (isIgnoringDisputedTrain(hit)) return null;
        if (currentPosition != null && hit.currentPosition != null) {
            int dy = Math.abs(currentPosition.getY() - hit.currentPosition.getY());
            if (dy > 10) return null;
        }
        return hit;
    }

    // Extract the best (closest, non-filtered) controller from
    private TrainAIController filterBestFromOccupancy(EdgeOccupancy occ) {
        if (occ == null) return null;

        TrainAIController best = null;

        TrainAIController a = filterGlobalHit(occ.first);
        TrainAIController b = (occ.count >= 2) ? filterGlobalHit(occ.second) : null;

        if (a != null && b != null) {
            // Both pass filters - pick the one closest to us on the edge
            double distA = Math.abs(a.myLeadingEdgePos - this.myLeadingEdgePos);
            double distB = Math.abs(b.myLeadingEdgePos - this.myLeadingEdgePos);
            best = (distA <= distB) ? a : b;
        } else {
            best = (a != null) ? a : b;
        }

        return best;
    }

    @Override
    public String toString() {
        return String.format("TrainAI[%s, state=%s, speed=%.2f, pos=%s]",
                shortId, currentState, currentSpeed,
                currentPosition != null ? currentPosition.toShortString() : "null");
    }
}
