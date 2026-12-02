/*
 * Max-pressure ramp metering implemented in IRIS -- Intelligent Roadway Information System
 * Copyright (C) 2025-2026 Michael Levin
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 */
package us.mn.state.dot.tms.server;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import us.mn.state.dot.sched.DebugLog;
import us.mn.state.dot.sched.TimeSteward;
import us.mn.state.dot.tms.EventType;
import us.mn.state.dot.tms.GeoLoc;
import us.mn.state.dot.tms.LaneCode;
import us.mn.state.dot.tms.MeterQueueState;
import us.mn.state.dot.tms.R_NodeHelper;
import us.mn.state.dot.tms.R_NodeType;
import static us.mn.state.dot.tms.R_NodeType.ENTRANCE;
import static us.mn.state.dot.tms.R_NodeType.STATION;
import us.mn.state.dot.tms.RampMeterHelper;
import static us.mn.state.dot.tms.RampMeterHelper.filterRate;
import static us.mn.state.dot.tms.RampMeterHelper.getMaxRelease;
import us.mn.state.dot.tms.SystemAttrEnum;
import static us.mn.state.dot.tms.server.Constants.FEET_PER_MILE;
import static us.mn.state.dot.tms.server.Constants.MISSING_DATA;
import us.mn.state.dot.tms.server.event.MaxPressureEvent;
import us.mn.state.dot.tms.units.Interval;
import static us.mn.state.dot.tms.units.Interval.HOUR;
import us.mn.state.dot.tms.server.event.MeterEvent;
import us.mn.state.dot.tms.server.maxpressure.CTMLink;
import us.mn.state.dot.tms.server.maxpressure.CTMNetwork;
import us.mn.state.dot.tms.server.maxpressure.DivergeNode;
import us.mn.state.dot.tms.server.maxpressure.EntranceLink;
import us.mn.state.dot.tms.server.maxpressure.ExitLink;
import us.mn.state.dot.tms.server.maxpressure.SimLink;
import us.mn.state.dot.tms.server.maxpressure.MergeNode;
import us.mn.state.dot.tms.server.maxpressure.SeriesNode;
import us.mn.state.dot.tms.server.maxpressure.SimNode;
import static us.mn.state.dot.tms.units.Interval.HOUR;

/**
 * Density-based Adaptive Metering Algorithm.
 *
 * I'm going to copy KAdaptive because it has a lot of what I need.
 * There doesn't seem to be an easy way to inherit from KAdaptive
 * because of its use of child classes and private methods.
 * I would need to replace some of KAdaptive.MeterState methods.
 */
public class MaxPressureAlgorithm implements MeterAlgorithmState {

    /** Enum for minimum limit control */
    enum MinimumRateLimit {
        passage_fail,
        storage_limit,
        wait_limit,
        target_min,
        backup_limit,
    };

    // are we running in a SUMO test environment?
    static public final boolean SUMO = false;

    /** Algorithm debug log */
    static public final DebugLog ALG_LOG = new DebugLog("max-pressure");

    /** Number of seconds for one time step */
    static public final int STEP_SECONDS = 30;

    /** used in my test version that connects to SUMO */
    static public final int SUMO_DELAY = 30;
    static public final int SIM_DELAY = SUMO? SUMO_DELAY : 0;

    /** Number of milliseconds for one time step */
    static private final int PERIOD_MS =
        (int) new Interval(STEP_SECONDS + SIM_DELAY).ms();

    /** time step for CTM in seconds */
    public static final double CTM_DT = STEP_SECONDS / 5.0;

    /** Shortest CTM link created at a lane change (miles). A lane change
     * closer than this to the previous node only changes the lane count. */
    static private final double MIN_LINK_MILES = 0.005;

    /** A lane drop this close upstream of an exit is the exit lane
     * diverging: the lane carries exiting traffic up to the exit, so the
     * drop is applied at the exit instead (miles). */
    static private final double EXIT_LANE_MILES = 0.05;

    /** Calculate steps per hour */
    static private final double STEP_HOUR =
        new Interval(STEP_SECONDS).per(HOUR);

    /** Number of seconds to store demand accumulator history */
    static private final int DEMAND_ACCUM_SECS = 600;

    /** Queue occupancy override threshold */
    static private final int QUEUE_OCC_THRESHOLD = 25;

    /** Number of seconds queue must be empty before resetting green */
    static private final int QUEUE_EMPTY_RESET_SECS = 60;

    /** Threshold to determine when queue is empty */
    static private final int QUEUE_EMPTY_THRESHOLD = -5;

    static private final float MAX_DELAY = 30.0f;

    /** Minimum rate */
    static private final float MIN_RATE = (int) Math.round(3600.0 / (MAX_DELAY / 2.0));

    /** Base percentage for backup minimum limit */
    static private final float BACKUP_LIMIT_BASE = 0.5f;

    /** Ratio for target waiting time to max wait time */
    static private final float WAIT_TARGET_RATIO = 0.75f;

    /** Ratio for target storage to max storage */
    static private final float STORAGE_TARGET_RATIO = 0.75f;

    /** Jam density (vehicles / mile) */
    static private final int K_JAM = 180;

    /** Minimum ramp storage length used for the ramp weight (feet), in
     * case a meter's storage is not configured */
    static private final int MIN_STORAGE_FT = 100;

    /** Minimum time to flush the ramp queue before stopping (seconds) */
    static private final int FLUSH_MIN_SECS = 120;

    /** Maximum time to flush before stopping, even if the queue
     * estimate is not empty (seconds) */
    static private final int FLUSH_MAX_SECS = 600;

    /** Ramp queue jam density (vehicles / mile) */
    static private final int K_JAM_RAMP = 140;

    // Fundamental diagram for the SUMO test network (610 EB).
    // Jam density from the vehicle type: 1 / (5.0 m length + 3.4 m min gap)
    // = 119.1 veh/km/lane. Free-flow speed is a least-squares triangular fit
    // to SUMO mainline flow-density data with capacity and jam density held
    // fixed (2026-12-01): SUMO's IDM speeds fall steadily with density, so
    // this is lower than the 60 mph speed limit.
    static private final double SUMO_FFS = 40.2;         // mph
    static private final double SUMO_CAPACITY = 2150.3;  // veh/hr/lane

    /** Weight on measured station density when correcting the CTM cells at
     * the upstream and downstream stations each step (0 = no correction) */
    static private final double DENSITY_CORRECTION = 0.5;

    // jam density (veh/mile/lane)
    static private final double K = SUMO? 119.1 * 1.609344 : (float) K_JAM;

    /** Ramp queue jam density (vehicles per foot) */
    static private final float JAM_VPF = (float) K_JAM_RAMP / FEET_PER_MILE;

    /** Calculate the number of steps for an interval */
    static private int steps(int seconds) {
        float secs = seconds;
        return Math.round(secs / STEP_SECONDS);
    }

    /** Convert single step vehicle count to flow rate.
    * @param v Vehicle count to convert.
    * @return Flow rate (vehicles / hour), or null for missing data. */
    static private Double flowRate(float v) {
        return (v >= 0) ? (v * STEP_HOUR) : null;
    }

    /** Convert step vehicle count to flow rate.
     * @param v Vehicle count to convert.
     * @param n_steps Number of time steps of vehicle count.
     * @return Flow rate (vehicles / hour) */
    static private int flowRate(float v, int n_steps) {
        if (v >= 0) {
            Interval period = new Interval(n_steps * STEP_SECONDS);
            float hour_frac = period.per(HOUR);
            return Math.round(v * hour_frac);
        } else
            return MISSING_DATA;
    }

    /** Convert flow rate to vehicle count for a given period.
     * @param flow Flow rate to convert (vehicles / hour).
     * @param per_sec Period for vehicle count (seconds).
     * @return Vehicle count over given period. */
    static private float vehCountPeriod(int flow, int per_sec) {
        if (flow >= 0 && per_sec > 0) {
            float hour_frac = HOUR.per(new Interval(per_sec));
            return flow * hour_frac;
        } else
            return MISSING_DATA;
    }

    /** States for all K adaptive algorithms */
    static private HashMap<String, MaxPressureAlgorithm> ALL_ALGS =
        new HashMap<String, MaxPressureAlgorithm>();

    /** Create algorithm state for a meter */
    static public MaxPressureAlgorithm createState(RampMeterImpl meter) {
        Corridor c = meter.getCorridor();

        if (c != null) {
            MaxPressureAlgorithm alg = lookupAlgorithm(c);
            if (alg.createMeterState(meter))
                return alg;
        }
        return null;
    }

    /** Lookup an algorithm for a corridor */
    static private MaxPressureAlgorithm lookupAlgorithm(Corridor c) {
        MaxPressureAlgorithm alg = ALL_ALGS.get(c.getName());
        if (null == alg) {
            alg = new MaxPressureAlgorithm(c);
            alg.log("adding");
            ALL_ALGS.put(c.getName(), alg);
        }
        return alg;
    }

    /** Metering corridor */
    private final Corridor corridor;

    /** Hash map of ramp meter states */
    private final HashMap<String, MeterState> meter_states =
        new HashMap<String, MeterState>();

    /** All entrance / station nodes on corridor */
    private final ArrayList<Node> nodes;

    /** Create a new MaxPressureAlgorithm */
    private MaxPressureAlgorithm(Corridor c) {
        corridor = c;
        nodes = createNodes();
        debug();
    }

    /** Create nodes from corridor structure */
    private ArrayList<Node> createNodes() {
        NFinder finder = new NFinder();
        corridor.findActiveNode(finder);
        return finder.nodes;
    }

    /** Node finder */
    private class NFinder implements Corridor.NodeFinder {
        private ArrayList<Node> nodes = new ArrayList<Node>();
        public boolean check(float m, R_NodeImpl rnode) {
            Node n = createNode(rnode, m);
            if (n != null)
                nodes.add(n);
            return false;
        }
    }

    static public void processAllStates() {
        long stamp = DetectorImpl.calculateEndTime(PERIOD_MS);
        Iterator<MaxPressureAlgorithm> it =
            ALL_ALGS.values().iterator();
        while (it.hasNext()) {
            MaxPressureAlgorithm alg = it.next();
            alg.updateStations(stamp);
            if (alg.isDone()) {
                alg.log("isDone: removing");
                it.remove();
            }
        }
    }

    private boolean isDone(){
        // this should trigger even if the meter is operating at 8pm.
        // If so, then validate() calls getMeterState() which removes the MeterState from meter_states due to the Corridor instance changing
        // That causes this loop to become valid.
        for (MeterState ms : meter_states.values()) {
            if (ms.meter.isOperating())
                return false;
        }
        return true;
    }

    /** Update the station nodes for the current interval */
    private void updateStations(long stamp) {
        // this runs the simulation that keeps track of vehicle densities
        for(String name : meter_states.keySet()){
            meter_states.get(name).updateStations(stamp);
        }
    }

    /** Create one node */
    private Node createNode(R_NodeImpl rnode, float mile) {
        switch (R_NodeType.fromOrdinal(rnode.getNodeType())) {
        case ENTRANCE:
            return new EntranceNode(rnode, mile);
        case EXIT:
            return new ExitNode(rnode, mile);
        case STATION:
            StationImpl stat = rnode.getStation();
            if (stat != null && stat.getActive())
                return new StationNode(rnode, mile, stat);
            // a station r_node without an active station (no detectors)
            // only marks the mainline lane count, e.g. at a lane drop
            if (rnode.getLanes() > 0)
                return new LaneNode(rnode, mile);
        }
        return null;
    }

    /** Get the samplers for ramp inflow to the mainline at an entrance.
     * Ramp inflow is all vehicles entering the mainline: metered plus HOV
     * bypass. In order of preference (non-abandoned detectors only):
     *   1. PASSAGE + BYPASS (what MnDOT ramps have in the field)
     *   2. MERGE (counts metered and bypass vehicles together)
     *   3. GREEN + BYPASS (green counts may be signal indications, not
     *      vehicles, and may be zero while the meter is off)
     * Note: a SamplerSet count is missing if any of its detectors is
     * missing, so a failed bypass detector drops the whole inflow. */
    static private SamplerSet rampInflowSamplers(R_NodeImpl rnode) {
        SamplerSet all = rnode.getSamplerSet();
        SamplerSet bypass = all.filter(LaneCode.BYPASS);
        SamplerSet passage = all.filter(LaneCode.PASSAGE);
        if (passage.size() > 0)
            return union(passage, bypass);
        SamplerSet merge = all.filter(LaneCode.MERGE);
        if (merge.size() > 0)
            return merge;
        return union(all.filter(LaneCode.GREEN), bypass);
    }

    /** Combine two sampler sets */
    static private SamplerSet union(SamplerSet a, SamplerSet b) {
        ArrayList<VehicleSampler> all = a.getAll();
        all.addAll(b.getAll());
        return new SamplerSet(all);
    }

    /** Debug corridor structure */
    private void debug() {
        log("-------- Corridor Structure --------");
        for (Node n : nodes)
            log(n.toString() + " mile=" + n.mile);
    }

    /** Log one message */
    public void log(String msg) {
        if (ALG_LOG.isOpen())
            ALG_LOG.log(corridor.getName() + ": " + msg);
    }

    /** Validate algorithm state for a meter */
    @Override
    public void validate(RampMeterImpl meter) {
        MeterState ms = getMeterState(meter);

        if (ms != null) {
            ms.validate();

            log(ms.toString());
            ms.logMeterEvent();
        } else {
            log("No  state for " + meter.getName()+" stored meter="+meter_states.get(meter.getName())+" corridor="+meter.getCorridor()+"|"+corridor);
        }
    }

    /** Get meter queue state enum value */
    @Override
    public MeterQueueState getQueueState(RampMeterImpl meter) {
        MeterState ms = getMeterState(meter);
        return (ms != null)
            ? ms.getQueueState()
            : MeterQueueState.UNKNOWN;
    }

    /** Get the meter state for a given ramp meter */
    private MeterState getMeterState(RampMeterImpl meter) {
        if (meter.getCorridor() == corridor){
            MeterState output = null;
            output = meter_states.get(meter.getName());
            return output;
        }
        else {
            // Meter must have been changed to a different
            // corridor; throw away old meter state
            log("removing meter state for "+meter.getName()+" corridor="+corridor+" meter.getCorridor()="+meter.getCorridor());
            meter_states.remove(meter.getName());
            return null;
        }
    }

    /** Create the meter state for a given ramp meter */
    private boolean createMeterState(RampMeterImpl meter) {
        EntranceNode en = findEntranceNode(meter);
        if (en != null) {
            MeterState ms = new MeterState(meter, en);
            meter_states.put(meter.getName(), ms);
            return true;
        } else
            return false;
    }

    /** Find an entrance node matching the given ramp meter.
     * @param meter Ramp meter to search for.
     * @return Entrance node matching ramp meter. */
    private EntranceNode findEntranceNode(RampMeterImpl meter) {
        R_NodeImpl rnode = findRNode(meter);

        if (null == rnode)
            return null;
        for (Node n : nodes) {
            if (n instanceof EntranceNode) {
                EntranceNode en = (EntranceNode) n;
                if (en.rnode.equals(rnode))
                    return en;
            }
        }
        if (ALG_LOG.isOpen())
        {
            log("Entrance " + rnode.getName() + " for " +
                meter.getName() + " not found");
        }
        return null;
    }

    /** Find node from meter onto this corridor */
    private R_NodeImpl findRNode(RampMeterImpl meter) {
        R_NodeImpl rnode = meter.getEntranceNode();
        if (null == rnode)
            return null;
        String cid = R_NodeHelper.getCorridorName(rnode);
        if (corridor.getName().equals(cid))
            return rnode;
        Corridor cor = BaseObjectImpl.corridors.getCorridor(cid);
        if (null == cor)
            return null;
        R_NodeImpl n = cor.findActiveNode(new ForkFinder(rnode));
        if (n != null)
            return n.getFork();
        else {
            log("Fork not found " + rnode.getName() +
                " for " + meter.getName());
            return null;
        }
    }

    /** Fork finder for CD roads */
    private class ForkFinder implements Corridor.NodeFinder {
        /** Entrance node of meter on CD road */
        private final R_NodeImpl rnode;
        /** Have we found the entrance node yet? */
        private boolean found;
        /** Create a fork finder */
        private ForkFinder(R_NodeImpl n) {
            rnode = n;
        }
        public boolean check(float m, R_NodeImpl n) {
            found |= (n == rnode);
            if (!found)
                return false;
            R_NodeImpl f = n.getFork();
            return (f != null) && corridor.getName().equals(
                R_NodeHelper.getCorridorName(f)
            );
        }
    }

    /** Node to manage station or entrance */
    abstract protected class Node {

        protected LaneCode lanecode;

        /** R_Node reference */
        protected final R_NodeImpl rnode;

        /** Mile point of the node */
        protected final float mile;

        /** Create a new node */
        protected Node(R_NodeImpl n, float m) {
            rnode = n;
            mile = m;
        }

        /** Get the distance to another node (in miles) */
        protected float distanceMiles(Node other) {
            return Math.abs(mile - other.mile);
        }
    }

    /** Node to manage station on corridor */
    protected class StationNode extends Node {

        /** StationImpl mapping this state */
        private final StationImpl station;

        /** Create a new station node. */
        public StationNode(R_NodeImpl rnode, float m, StationImpl st) {
            super(rnode, m);

            // Classify by the non-abandoned detectors only (SamplerSet.filter
            // skips abandoned detectors), so retiring a detector in the
            // database also removes it from the CTM.
            SamplerSet all = rnode.getSamplerSet();
            if (all.filter(LaneCode.MERGE).size() > 0
                || all.filter(LaneCode.PASSAGE).size() > 0
                || all.filter(LaneCode.GREEN).size() > 0)
                lanecode = LaneCode.MERGE;
            else if (all.filter(LaneCode.EXIT).size() > 0)
                lanecode = LaneCode.EXIT;
            else
                lanecode = LaneCode.MAINLINE;

            station = st;
        }

        /** Get a string representation of a station node */
        @Override
        public String toString() {
            return "SN:" + station.getName();
        }
    }

    /** Station r_node without detectors: marks where the number of
     * mainline lanes changes. Never used as a detector station. */
    class LaneNode extends Node {

        /** Create a new lane node */
        public LaneNode(R_NodeImpl rnode, float m) {
            super(rnode, m);
            lanecode = LaneCode.MAINLINE;
        }

        /** Get a string representation of a lane node */
        @Override
        public String toString() {
            return "LN:" + rnode.getName();
        }
    }

    /** Node to manage an exit from the corridor. In the field, exit
     * detectors (lane code X) are on EXIT r_nodes. An exit without working
     * exit detectors is treated as a plain mainline point (ignored). */
    class ExitNode extends Node {

        /** Create a new exit node */
        public ExitNode(R_NodeImpl rnode, float m) {
            super(rnode, m);
            lanecode = (rnode.getSamplerSet().filter(LaneCode.EXIT).size() > 0)
                ? LaneCode.EXIT
                : LaneCode.MAINLINE;
        }

        /** Get a string representation of an exit node */
        @Override
        public String toString() {
            return "XN:" + rnode.getName();
        }
    }

    /** Node to manage entrance onto corridor */
    class EntranceNode extends Node {

        /** Create a new entrance node */
        public EntranceNode(R_NodeImpl rnode, float m) {
            super(rnode, m);
            lanecode = LaneCode.MERGE;
        }

        /** Get a string representation of an entrance node */
        @Override
        public String toString() {
            return "EN:" + rnode.getName();
        }
    }

    /** Enum for metering phase.
     * Ordinals must match iris.metering_phase ids in the database
     * (0 = not started, 1 = metering, 2 = flushing, 3 = stopped),
     * because events log phase.ordinal(). */
    private enum MeteringPhase {
        not_started,
        metering,
        flushing,
        stopped,
    };

    /** Ramp meter state */
    class MeterState {

        /** Meter at this entrance */
        private final RampMeterImpl meter;

        /** Entrance node for the meter */
        private final EntranceNode node;

        /** Station node association */
        private final Node s_node;

        /** Queue sampler set */
        private final SimpleCCSamplerSet queue;

        /** Passage sampler set */
        private final SimpleCCSamplerSet passage;

        /** Merge sampler set */
        private final SimpleCCSamplerSet merge;

        /** Bypass sampler set */
        private final SimpleCCSamplerSet bypass;

        /** Green count sampler set */
        private final SimpleCCSamplerSet green;

        /** Metering phase */
        private MeteringPhase phase = MeteringPhase.not_started;

        /** Is the meter currently metering (or flushing)? */
        private boolean isMetering() {
            return phase == MeteringPhase.metering ||
                   phase == MeteringPhase.flushing;
        }

        /** Minimum metering rate (vehicles / hour) */
        private int min_rate;

        /** Current metering rate (vehicles / hour) */
        private int release_rate = 0;

        /** Maximum metering rate (vehicles / hour) */
        private int max_rate;

        private boolean smoothing = true;
        private double smoothing_factor = 0.2;

        /** Cumulative demand count (vehicles) */
        private float demand_accum = 0;

        /** Cumulative demand history (vehicles) */
        private final BoundedSampleHistory demand_accum_hist =
                new BoundedSampleHistory(steps(DEMAND_ACCUM_SECS));

        /** Demand adjustment (vehicles) */
        private float demand_adj = 0;

        /** Tracking queue demand rate (vehicles / hour) */
        private int tracking_demand = 0;

        /** Time spent in the current flushing phase (seconds) */
        private int flushing_secs = 0;

        /** Passage sampling good (latches until queue empty) */
        private boolean passage_good = true;

        /** Cumulative passage count (vehicles) */
        private int passage_accum = 0;

        /** Queue demand history (vehicles / hour) */
        private final BoundedSampleHistory demand_hist =
            new BoundedSampleHistory(steps(300));

        /** Cumulative green count (vehicles) */
        private int green_accum = 0;

        /** Time queue has been empty (seconds) */
        private int queue_empty_secs = 0;

        /** Time queue has been backed-up (seconds) */
        private int queue_backup_secs = 0;

        /** Total occupancy for duration of a queue backup */
        private int backup_occ = 0;

        /** Ratio for min rate to target rate */
	static private final float TARGET_MIN_RATIO = 0.75f;

        /** Controlling minimum rate limit */
        private MinimumRateLimit limit_control = MinimumRateLimit.target_min;

        /** End time stamp */
        private long stamp;

        // upstream node, node at merge point, downstream, node for mainline
        private StationNode upstream;
        private StationNode downstream;

        /** Ramp queue storage length (miles), from the meter's storage */
        private double ramp_length;

        /** Number of ramp lanes queueing at the meter */
        private int ramp_lanes;

        private double Q_r; // ramp capacity
        private double K_r; // ramp jam density
        private double Q_u, Q_d;

        private double L_u, L_d;

        // construct CTM model of the region around this ramp meter
        // this may require multiple merge/diverge nodes
        // depending on where my upstream and downstream detectors are located
        private CTMNetwork network;

        // point queue model for ramp, this is number of vehicles in queue
        private double ramp_queue;

        // store weights so that I can output them
        private double upstream_weight, ramp_weight, downstream_weight;
        private double pressure_ud, pressure_rd;
        private double R_d, S_ud, S_rd;

        /** Create a new meter state */
        public MeterState(RampMeterImpl mtr, EntranceNode en) {
            meter = mtr;
            node = en;

            s_node = en;
            // I need the free flow speed
            double v_r = 45; // ramp free flow speed

            double min_link_len = 60.0 * STEP_SECONDS / 3600;

            log(mtr.getGeoLoc().getName() + " " + en.rnode.getName());
            upstream = findUpstreamStation(en, min_link_len);
            downstream = findDownstreamStation(en, min_link_len);

            log("\tupstream  " + upstream +
                " (" + upstream.mile + ") merge " + en +
                " (" + en.mile + ") downstream " + downstream +
                " (" + downstream.mile + ") min is " + min_link_len
            );

            if (downstream == null) {
                log(mtr.getEntranceNode().getName() + " " + min_link_len);
            }

            // ramp layout from the meter: lanes (single / dual meter) and
            // queue storage length per lane (feet)
            ramp_lanes = Math.max(1, meter.getLaneCount());
            ramp_length = (double) Math.max(meter.getStorage(), MIN_STORAGE_FT)
                / FEET_PER_MILE;
            int upstream_lanes = upstream.rnode.getLanes(); // number of lanes on upstream. Used for capacity, etc.
            int downstream_lanes = downstream.rnode.getLanes();

            double K_u = upstream_lanes * K;
            K_r = ramp_lanes * K;
            double K_d = downstream_lanes * K;

            double v_u = getFFSpeed(upstream.rnode.getSpeedLimit());
            double v_d = getFFSpeed(downstream.rnode.getSpeedLimit());

            // capacity
            // can adjust these for ACC if desired
            Q_r = SUMO? 2107 : getCapacity(45);
            release_rate = (int) Q_r; // meter starts as off
            L_u = en.mile - upstream.mile;
            L_d = downstream.mile - en.mile;
            network = constructCTMNetwork();
            // total (all-lane) capacities of the links at the center merge,
            // matching the CTM merge model's capacities
            Q_u = getCapacity(v_u) * network.getUpstreamLanes();
            Q_d = getCapacity(v_d) * network.getDownstreamLanes();
            log(network.toString());
            ramp_queue = 0;
            stamp = DetectorImpl.calculateEndTime(PERIOD_MS);
            long max_lookback_r = STEP_SECONDS * 10 * 1000;

            min_rate = (int)MIN_RATE;
            max_rate = (int)Q_r;

            // I want cumulative counts to obtain queue counts
            queue = new SimpleCCSamplerSet(meter.getSamplerSet(LaneCode.QUEUE), stamp);
            passage = new SimpleCCSamplerSet(meter.getSamplerSet(LaneCode.PASSAGE), stamp);
            merge = new SimpleCCSamplerSet(meter.getSamplerSet(LaneCode.MERGE), stamp);
            bypass = new SimpleCCSamplerSet(meter.getSamplerSet(LaneCode.BYPASS), stamp);
            green = new SimpleCCSamplerSet(meter.getSamplerSet(LaneCode.GREEN), stamp);
        }

        /** Capacity per lane (veh/hr/lane) */
        private double getCapacity(double ffspeed) {
            if (SUMO) {
                return SUMO_CAPACITY;
            } else {
                // HCM basic freeway segment capacity
                return Math.min(2400, 2200 + 10 * (Math.min(70, ffspeed) - 50));
            }
        }

        /** Congested wave speed (mph), from a triangular fundamental
         * diagram through capacity Q at critical density Q/v and zero
         * flow at jam density K: w = Q / (K - Q/v). */
        public double getW(double ffspeed) {
            double Q = getCapacity(ffspeed);
            return Q / (K - Q / ffspeed);
        }

        /** Free-flow speed (mph) */
        private double getFFSpeed(double speed_limit) {
            if (SUMO) {
                return SUMO_FFS;
            } else {
                // HCM-style estimate for multilane freeways: speed limit + 5
                return speed_limit + 5;
            }
        }

        private CTMNetwork constructCTMNetwork() {
            // rely on upstream and downstream points to model everything in-between

            List<SimNode> simnodes = new ArrayList<>();
            List<SimLink> simlinks = new ArrayList<>();
            MergeNode center_merge = null;

            Node curr = upstream;
            Node next = curr;
            SimNode start_node = null;

            EntranceLink upstream_link = new EntranceLink(
                upstream.rnode, upstream.rnode.getSamplerSet().filter(LaneCode.MAINLINE)
            );
            SimNode curr_build = new SeriesNode(upstream.rnode, upstream_link);
            simlinks.add(upstream_link);
            simnodes.add(curr_build);



            double length = 0;

            // Mainline lane count. Entrance and exit r_nodes store the number
            // of RAMP lanes, so only station r_nodes (with or without
            // detectors) give the mainline lane count. Where a station's lane
            // count differs from the current one (lane drop, auxiliary lane),
            // the link ends there and a new link with the new lane count
            // starts, connected by a SeriesNode.
            int numLanes = upstream.rnode.getLanes();
            // lane drop deferred to the next exit (see EXIT_LANE_MILES)
            int exitLaneDrop = -1;

            Iterator<Node> iter = nodes.iterator();

            while (iter.next() != upstream);

            while (curr != downstream) {
                curr = next;
                next = iter.next();
                length += next.mile - curr.mile;
                double v = getFFSpeed(curr.rnode.getSpeedLimit());
                double Q = getCapacity(v) * numLanes;
                double w = getW(v);
                double K_link = K * numLanes;

                // I need to use the detector lane code of the detector at curr to find the type
                if (next.lanecode == LaneCode.MAINLINE) {
                    if (next == downstream) {
                        CTMLink mainline = new CTMLink(length, numLanes, v, Q, w, K_link);
                        curr_build.setMainlineOut(mainline);
                        SamplerSet sampler = next.rnode.getSamplerSet().filter(LaneCode.MAINLINE);
                        ExitLink exit = new ExitLink(next.rnode, sampler);

                        curr_build = new SeriesNode(next.rnode, mainline, exit);
                        simnodes.add(curr_build);
                        simlinks.add(mainline);
                        simlinks.add(exit);
                        // if curr = downstream, then we are done with the entire network
                        break;
                    }
                    // otherwise, this is a detector loop that I'm not using
                    // (because it's too close to the meter). Ignore it,
                    // unless the number of lanes changes here.
                    int lanes_here = laneChangeAt(next, numLanes);
                    if (lanes_here > 0 && lanes_here < numLanes
                        && isExitLaneDrop(next))
                    {
                        exitLaneDrop = lanes_here;
                        lanes_here = -1;
                    }
                    if (lanes_here > 0) {
                        if (length > MIN_LINK_MILES) {
                            CTMLink mainline = new CTMLink(length, numLanes, v, Q, w, K_link);
                            curr_build.setMainlineOut(mainline);
                            curr_build = new SeriesNode(next.rnode, mainline);
                            simnodes.add(curr_build);
                            simlinks.add(mainline);
                            length = 0;
                        }
                        numLanes = lanes_here;
                    }
                }
                else if(next.lanecode == LaneCode.MERGE) {
                    CTMLink mainline = new CTMLink(length, numLanes, v, Q, w, K_link);
                    curr_build.setMainlineOut(mainline);

                    // ramp inflow to the mainline is metered (GREEN) plus
                    // HOV bypass (BYPASS) vehicles
                    EntranceLink ent = new EntranceLink(next.rnode,
                        rampInflowSamplers(next.rnode), Q_r);

                    curr_build = new MergeNode(next.rnode, mainline, ent);
                    simnodes.add(curr_build);
                    simlinks.add(mainline);
                    simlinks.add(ent);
                    if (next == s_node) {
                        center_merge = (MergeNode) curr_build;
                    }
                    length = 0; // reset length
                }
                else if(next.lanecode == LaneCode.EXIT) {
                    CTMLink mainline = new CTMLink(length, numLanes, v, Q, w, K_link);
                    curr_build.setMainlineOut(mainline);
                    ExitLink exit = new ExitLink(next.rnode,
                        next.rnode.getSamplerSet().filter(LaneCode.EXIT));
                    curr_build = new DivergeNode(next.rnode, mainline, exit);
                    simnodes.add(curr_build);
                    simlinks.add(mainline);
                    simlinks.add(exit);
                    length = 0; // reset length
                    if (exitLaneDrop > 0) {
                        numLanes = exitLaneDrop;
                        exitLaneDrop = -1;
                    }
                }

                // if type = exit, create divergenode
                // if type = merge, create mergenode
                // if type = detector, add to length. Ignore unless it is equal to downstream, then create exitnode
            }

            Collections.reverse(simlinks); // I want downstream links handled first so that excess exiting flow gets propagated backwards
            Collections.reverse(simnodes);

            // I need to find all nodes in between upstream and downstream
            // such nodes could be detectors (ignore), on-ramps (merge), or off-ramps (diverge)
            // the start of the segment is a SeriesNode and EntranceLink
            // the end of the segment is a SeriesNode and ExitLink
            CTMNetwork output = new CTMNetwork(center_merge, simnodes, simlinks);
            return output;
        }

        /** Get the new mainline lane count if it changes at a node.
         * @return lanes at a station r_node (detectors or not) whose lane
         *         count differs from the current one, otherwise -1. */
        private int laneChangeAt(Node n, int current_lanes) {
            if ((n instanceof StationNode || n instanceof LaneNode)
                && n.lanecode == LaneCode.MAINLINE) {
                int l = n.rnode.getLanes();
                if (l > 0 && l != current_lanes)
                    return l;
            }
            return -1;
        }

        /** Check if a lane drop at a node is an exit lane diverging, i.e.
         * the next node is an exit within EXIT_LANE_MILES. */
        private boolean isExitLaneDrop(Node n) {
            int i = nodes.indexOf(n);
            if (i < 0 || i + 1 >= nodes.size())
                return false;
            Node after = nodes.get(i + 1);
            return after.lanecode == LaneCode.EXIT
                && after.mile - n.mile <= EXIT_LANE_MILES;
        }

        private StationNode findUpstreamStation(Node start, double min_link_len) {
            // assume that nodes are in sorted order
            // s_node is the base point. I want the closest node with distance > min_link_len
            StationNode closest = null;
            short road_dir = start.rnode.getGeoLoc().getRoadDir();

            for (Node n : nodes) {
                if (start.mile - n.mile > min_link_len) {
                    if ((n instanceof StationNode) && n.rnode.getSamplerSet().filter(LaneCode.MAINLINE).size() > 0
                             && n.rnode.getGeoLoc().getRoadDir() == road_dir)
                    {
                        closest = (StationNode) n;
                    }
                } else {
                    // we've gone too far
                    break;
                }
            }

            return closest;
        }

        private StationNode findDownstreamStation(Node start, double min_link_len) {
            // assume nodes in sorted order
            // s_node is the base point. I want the closest node with distance > min_link_len
            short road_dir = start.rnode.getGeoLoc().getRoadDir();

            for (Node n : nodes) {
                // first matching node is the closest
                if ((n instanceof StationNode) && (n.mile - start.mile  > min_link_len) && n.rnode.getSamplerSet().filter(LaneCode.MAINLINE).size() > 0 && n.rnode.getGeoLoc().getRoadDir() == road_dir) {
                    return (StationNode) n;
                }
            }
            return null;
        }

        /** Validate meter state.
         *   - Update state timers.
         *   - Update passage flow and accumulator.
         *   - Update demand flow and accumulator.
         *   - Calculate metering rate. */
        private void validate() {
            stamp = DetectorImpl.calculateEndTime(PERIOD_MS);
            try {
                // these are copied by k-adaptive and used to determine the minimum metering rate
                // NOTE: these must happen in proper order (according to KAdaptive)
                checkQueueBackedUp();
                checkQueueEmpty();
                updatePassageState();
                updateDemandState();

                max_rate = filterRate(calculateMaximumRate());
                min_rate = filterRate(Math.min(max_rate, Math.max(calculateMinimumRate(), (int)MIN_RATE))); // if min rate is less than max rate for some reason, use max rate

                if (s_node != null)
                    calculateMeteringRate();
            }
            catch (Exception ex) {
                log(ex.toString());
            }
        }


        /** Update ramp passage output state */
        private void updatePassageState() {
            int passage_vol = calculatePassageCount();

            if (passage_vol >= 0)
                passage_accum += passage_vol;
            else
                passage_good = false;
            int green_vol = green.getVehCount(stamp, PERIOD_MS);
            if (green_vol > 0)
                green_accum += green_vol;
        }

        /** Calculate passage count (vehicles).
        * @return Passage vehicle count */
        private int calculatePassageCount() {
            int vol = passage.getVehCount(stamp, PERIOD_MS);
            if (vol >= 0)
                return vol;
            vol = merge.getVehCount(stamp, PERIOD_MS);
            if (vol >= 0) {
                int b = bypass.getVehCount(stamp, PERIOD_MS);
                if (b > 0) {
                    vol -= b;
                    if (vol < 0)
                        return 0;
                }
                return vol;
            }
            return MISSING_DATA;
       }

        /** Check the queue backed-up state */
        private void checkQueueBackedUp() {
            if (isQueueOccupancyHigh()) {
                queue_backup_secs += STEP_SECONDS;
                backup_occ += queue.getMaxOccupancy(stamp, PERIOD_MS);
            } else {
                queue_backup_secs = 0;
                backup_occ = 0;
            }
        }

        /** Check if queue is empty */
        private void checkQueueEmpty() {
            if (isQueuePossiblyEmpty())
                queue_empty_secs += STEP_SECONDS;
            else
                queue_empty_secs = 0;
            // Get rid of unused greens
            if (queue_empty_secs > QUEUE_EMPTY_RESET_SECS &&
                isPassageBelowGreen())
            {
                green_accum = passage_accum;
            }
        }

        /** Get queue demand count for the current period */
        private float queueDemandCount() {
            float vol = queue.getVehCount(stamp, PERIOD_MS);
            if (vol >= 0)
                return vol;
            else {
                int target = getDefaultTarget();
                return vehCountPeriod(target, STEP_SECONDS);
            }
        }

        /** Calculate the demand adjustment.
         * @return Demand adjustment (number of vehicles) */
        private float calculateDemandAdjustment() {
            return estimateDemandUndercount()
                 - estimateDemandOvercount();
        }

        /** Estimate demand undercount when occupancy is high.
         * @return Demand undercount (may be negative). */
        private float estimateDemandUndercount() {
            return queueFullRatio() * availableStorage();
        }

        /** Estimate the queue full ratio.
         * @return Ratio from 0 to 1. */
        private float queueFullRatio() {
            float qor = queueOccRatio();
            float qbr = queueRatio(queue_backup_secs);
            return Math.max(qor, qbr);
        }

        /** Get queue occupancy ratio.  Map occupancy values between
         * QUEUE_OCC_THRESHOLD and 100% to a range of 0 and 1.
         * @return Ratio from 0 to 1. */
        private float queueOccRatio() {
            float o = queue.getMaxOccupancy(stamp, PERIOD_MS)
                    - QUEUE_OCC_THRESHOLD;
            return (o > 0)
                 ? Math.min(o / (100 - QUEUE_OCC_THRESHOLD), 1)
                 : 0;
        }

        /** Calculate a queue ratio.
         * @param secs Number of seconds.
         * @return Ratio compared to max wait time, between 0 and 1. */
        private float queueRatio(int secs) {
            return Math.min(2 * secs / maxWaitTime(), 1);
        }

        /** Estimate the available storage in queue.
         * @return Available storage (vehicles, may be negative). */
        private float availableStorage() {
            if (passage_good) {
                float q_len = Math.max(estimateQueueLength(), 0);
                return maxStorage() - q_len;
            } else
                return maxStorage() / 3;
        }

        /** Estimate demand overcount when queue is empty.
         * @return Vehicle overcount at queue detector (may be negative). */
        private float estimateDemandOvercount() {
            return queueRatio(queue_empty_secs) * estimateQueueLength();
        }

        /**
         * I would like to obtain the exact queue length using cumulative counts from detectors.
         * Failing that, I will return KAdaptive's estimated queue length.
         */
        private float getQueueLength(long stamp){
            float output = getCCQueueLength(stamp);

            if(output >= 0){
                return output;
            }
            else{
                return estimateQueueLength();
            }
        }

        /** Estimate the length of queue (vehicles).
         * This is copied from KAdaptive queueLength().
         * I am relabeling it as "estimate queue length" because calculating the queue length from cumulative counts is preferred.
         * @return Queue length (may be negative). */
        private float estimateQueueLength() {
            return (passage_good)
                 ? (demand_accum - passage_accum)
                 : 0;
        }

        /**
         * I want to estimate the queue length as the number of vehicles in between the PASSAGE and QUEUE detectors
            this only works if both detectors exist and are sampling properly
            I will first check this. As a backup, I will estimate queue length using the method from KAdaptive
            I will return -1 if I do not have good data here.
         */
        private float getCCQueueLength(long stamp) {
            if(queue.isPerfect()){
                double queuein = queue.getCumulativeCount(stamp, PERIOD_MS);
                double queueout = -1;

                // MERGE count = PASSAGE count + BYPASS count = GREEN count + BYPASS count
                // BYPASS (HOV) vehicles never enter the meter queue, so queue
                // outflow is PASSAGE, or MERGE - BYPASS, or GREEN.
                if (passage.isPerfect()) {
                    queueout = passage.getCumulativeCount(stamp, PERIOD_MS);
                }
                else if (merge.isPerfect() && (bypass.isEmpty() || bypass.isPerfect())) {
                    queueout = merge.getCumulativeCount(stamp, PERIOD_MS);

                    if (!bypass.isEmpty()) {
                        queueout -= bypass.getCumulativeCount(stamp, PERIOD_MS);
                    }
                }
                else if (green.isPerfect()) {
                    queueout = green.getCumulativeCount(stamp, PERIOD_MS);
                }

                if(queueout >= 0){
                    return (float)(queuein - queueout);
                }
            }

            return -1;

        }

        /** Get the default target metering rate (vehicles / hour) */
        private int getDefaultTarget() {
            int t = meter.getTarget();
            return (t > 0) ? t : getMaxRelease();
        }

        /** Check if the queue is possibly empty */
        private boolean isQueuePossiblyEmpty() {
            return isQueueFlowLow() && !isQueueOccupancyHigh();
        }

        /** Check if the queue flow is low.  If the passage detector
         * is not good, assume this is false. */
        private boolean isQueueFlowLow() {
            return (passage_good)
                 ? (isDemandBelowPassage() || isPassageBelowGreen())
                 : false;
        }

        /** Check if cumulative demand is below cumulative passage */
        private boolean isDemandBelowPassage() {
            return estimateQueueLength() < QUEUE_EMPTY_THRESHOLD;
        }

        /** Check if queue occupancy is above threshold */
        private boolean isQueueOccupancyHigh() {
            float occ = queue.getMaxOccupancy(stamp, PERIOD_MS);
            return occ > QUEUE_OCC_THRESHOLD;
        }

        /** Check if cumulative passage is below cumulative green */
        private boolean isPassageBelowGreen() {
            return violationCount() < QUEUE_EMPTY_THRESHOLD;
        }

        /** Calculate violation count (passage above green count) */
        private int violationCount() {
            return (passage_good)
                 ? (passage_accum - green_accum)
                 : 0;
        }

        /** Get meter queue state enum value */
        private MeterQueueState getQueueState() {
            if (isMetering()) {
                if (isQueueFull())
                    return MeterQueueState.FULL;
                else if (!passage_good)
                    return MeterQueueState.UNKNOWN;
                else if (isQueueEmpty())
                    return MeterQueueState.EMPTY;
                else
                    return MeterQueueState.EXISTS;
            }
            return MeterQueueState.UNKNOWN;
        }

        /** Check if the ramp meter queue is full */
        private boolean isQueueFull() {
            return isQueueOccupancyHigh() ||
                  (isQueueLimitFull() && !isPassageBelowGreen());
        }

        /** Check if the meter queue is full (by storage/wait limit) */
        private boolean isQueueLimitFull() {
            return queue.isPerfect() &&
                   passage_good &&
                  (isQueueStorageFull());
        }

        /** Check if the ramp queue storage is full */
        private boolean isQueueStorageFull() {
            return estimateQueueLength() >= targetStorage();
        }

        /** Check if the meter queue is empty (KAdaptive queue estimate:
         * demand-adjusted queue demand minus passage) */
        private boolean isQueueEmpty() {
            return estimateQueueLength() < 1;
        }

        private void updateDemandState() {
            float dem_veh = queueDemandCount();
            float da = demand_accum;
            // Calculate demand without adjustment
            demand_accum += dem_veh;
            demand_adj = calculateDemandAdjustment();
            float adjusted_dem = Math.max(dem_veh + demand_adj, 0);
            demand_hist.push(flowRate(adjusted_dem));

            // Recalculate demand with adjustment
            demand_accum = da + adjusted_dem;
            demand_accum_hist.push((double) demand_accum);
            tracking_demand = trackingDemand();
        }

        /** Calculate tracking demand rate at queue detector.
        * @return Tracking demand flow rate (vehicles / hour) */
        private int trackingDemand() {
            Double d = demand_hist.average();
            return (d != null)
                ?	(int) Math.round(d)
                : getDefaultTarget();
        }

        /** Calculate target minimum rate.
        * @return Target minimum rate (vehicles / hour). */
        private int targetMinRate() {
            return Math.round(tracking_demand * TARGET_MIN_RATIO);
        }

        private int calculateMinimumRate() {
            if (passage_good) {
                limit_control = MinimumRateLimit.target_min;
                return calculateMinimumRate(targetMinRate());
            } else {
                limit_control = MinimumRateLimit.passage_fail;
                return tracking_demand;
            }
        }

        /** Calculate minimum rate (vehicles / hour).
         * Copied from K-adaptive: I want to include K-adaptive queue
         * length protections */
        private int calculateMinimumRate(int r) {
            int qsl = queueStorageLimit();
            if (qsl > r) {
                r = qsl;
                limit_control = MinimumRateLimit.storage_limit;
            }
            int qwl = queueWaitLimit();
            if (qwl > r) {
                r = qwl;
                limit_control = MinimumRateLimit.wait_limit;
            }
            int bml = backupMinLimit();
            if (bml > r) {
                r = bml;
                limit_control = MinimumRateLimit.backup_limit;
            }
            return r;
        }

        private int queueWaitLimit() {
            assert passage_good;
            int wait_limit = 0;
            int wait_target = targetWaitTime();
            int wait_steps = steps(wait_target);
            for (int i = 1; i <= wait_steps; i++) {
                int dem = Math.round(cumulativeDemand(wait_steps - i));
                int pass_min = dem - passage_accum;
                int limit = flowRate(pass_min, i);
                wait_limit = Math.max(limit, wait_limit);
            }
            return wait_limit;
        }

        /** Get the total cumulative demand (vehicles).
         * @param step Time step in past (0 for current).
         * @return Cumulative demand at specified time. */
        private float cumulativeDemand(int step) {
            Double d = demand_accum_hist.get(step);
            return (d != null) ? d.floatValue() : 0;
        }

        /** Calculate queue storage limit.  Project into the future the
         * duration of the target wait time.  Using the target demand,
         * estimate the cumulative demand at that point in time.  From
         * there, subtract the target ramp storage count to find the
         * required cumulative passage vehicle count at that time.
         * @return Queue storage limit (vehicles / hour). */
        private int queueStorageLimit() {
            assert passage_good;
            float proj_arrive = vehCountPeriod(tracking_demand,
                    targetWaitTime());
            float demand_proj = demand_accum + proj_arrive;
            int req = Math.round(demand_proj - targetStorage());
            int pass_min = req - passage_accum;
            return flowRate(pass_min, steps(targetWaitTime()));
        }

        /** Calculate the target storage on the ramp (vehicles) */
        private float targetStorage() {
            return maxStorage() * STORAGE_TARGET_RATIO;
        }

        /** Calculate the maximum storage on the ramp (vehicles) */
        private float maxStorage() {
            int stor_ft = meter.getStorage() * meter.getLaneCount();
            return stor_ft * JAM_VPF;
        }

        /** Get the target wait time (seconds) */
        private int targetWaitTime() {
            return Math.round(maxWaitTime() * WAIT_TARGET_RATIO);
        }

        /** Get the max wait time (seconds) */
        private float maxWaitTime() {
            return Math.max(meter.getMaxWait(), 1);
        }

        /** Calculate backup minimum limit.
         * @return Backup minimum limit (vehicles / hour). */
        private int backupMinLimit() {
            // NOTE: The following is the proper calculation:
            //    occ_avg = backup_occ / steps(queue_backup_secs)
            //    backup_mins = queue_backup_secs / 60.0f
            //    ratio = 50 + occ_avg * backup_mins
            // This can be simplified to this:
            //    ratio = 50 + backup_occ * STEP_SECONDS *
            //        queue_backup_secs / (queue_backup_secs * 60)
            // Which can be further simplified to:
            //    ratio = 50 + backup_occ * STEP_SECONDS / 60
            float ratio = BACKUP_LIMIT_BASE + backup_occ *
                    STEP_SECONDS / (60.0f * 100.0f);
            return Math.round(tracking_demand * ratio);
        }

        /** Calculate target maximum rate.
         * @return Target maxumum rate (vehicles / hour). */
        private int calculateMaximumRate() {
            return RampMeterHelper.getMaxRelease();
        }

        private void updateStations(long stamp){
            network.simulateLastTimestep(stamp, PERIOD_MS);
            if (DENSITY_CORRECTION > 0)
                network.correctBoundaryDensities(stamp, PERIOD_MS, DENSITY_CORRECTION);
        }

        /** Calculate the metering rate */
        private void calculateMeteringRate() {


            long stamp = DetectorImpl.calculateEndTime(PERIOD_MS);

            // I need sending flow, receiving flow for mainline and ramp
            S_rd = getRampSendingFlow(stamp); // units of veh
            S_ud = network.getUpstreamSendingFlow(); // units of veh
            R_d = network.getDownstreamReceivingFlow(); // units of veh

            // these are weighting factors
            double c_u = 1.0 / network.getUpstreamLanes();
            // weight by number of upstream lanes so that the weights are more comparable
            double c_r = 1.0 / ramp_lanes;
            double c_d = 1.0 / network.getDownstreamLanes();

            // these are the position weights
            downstream_weight = c_d * network.getDownstreamWeight(false);
            ramp_weight = c_r * getRampWeight(stamp);
            upstream_weight = c_u * network.getUpstreamWeight(false);

            pressure_ud = upstream_weight - downstream_weight;
            pressure_rd = ramp_weight - downstream_weight;


            int new_rate = calcBestRate(S_ud, S_rd, R_d, pressure_ud, pressure_rd, min_rate, max_rate);

            // added logging so if anything breaks, we have some idea of what was going on.
            log(stamp+" "+meter.getName()+" weights: "+upstream_weight+" "+ramp_weight+" "+downstream_weight);
            log("\t rate="+new_rate+" "+pressure_ud+" "+pressure_rd);

            if (smoothing) {
                new_rate = smoothRate(new_rate, release_rate, min_rate, max_rate);
            }

            // Phase transitions (as in KAdaptive, with max-pressure
            // deciding when to meter):
            //   not_started / stopped -> metering: new_rate < max_rate
            //   metering -> flushing: new_rate >= max_rate; release at
            //       max_rate
            //   flushing -> stopped: after FLUSH_MIN_SECS, once the queue
            //       is empty, or after FLUSH_MAX_SECS
            //   flushing -> metering: new_rate < max_rate again
            if (new_rate < max_rate) {
                if (!isMetering()) {
                    // same as KAdaptive start/restart: clear queue
                    // accumulators and the passage_good latch
                    resetAccumulators();
                }
                phase = MeteringPhase.metering;
                meter.setRatePlanned(new_rate);
                release_rate = new_rate;
            }
            else if (phase == MeteringPhase.metering) {
                flushing_secs = 0;
                startFlushing();
            }
            else if (phase == MeteringPhase.flushing) {
                flushing_secs += STEP_SECONDS;
                if (isFlushDone())
                    stopMetering();
                else
                    startFlushing();
            }
            else {
                // not_started or stopped: meter stays off
                stopMetering();
            }
        }

        /** Release at max_rate to flush the ramp queue */
        private void startFlushing() {
            phase = MeteringPhase.flushing;
            meter.setRatePlanned(max_rate);
            // record the rate actually sent to the meter, so that
            // smoothing can return to metering from max_rate
            release_rate = max_rate;
        }

        /** Check if flushing is done: the minimum flush time has passed
         * and the queue is empty, or the maximum flush time has passed */
        private boolean isFlushDone() {
            return flushing_secs >= FLUSH_MIN_SECS &&
                  (isQueueEmpty() || flushing_secs >= FLUSH_MAX_SECS);
        }

        /** Turn the meter off; a flushing meter becomes stopped */
        private void stopMetering() {
            if (phase == MeteringPhase.flushing)
                phase = MeteringPhase.stopped;
            meter.setRatePlanned(null);
            release_rate = (int) Q_r;
        }

        /** Reset the demand / passage accumulators (copied from KAdaptive) */
        private void resetAccumulators() {
            demand_accum = 0;
            demand_accum_hist.clear();
            demand_adj = 0;
            passage_good = true;
            passage_accum = 0;
            green_accum = 0;
        }

        /**
         * This prevents large changes in the rate by limiting the rate to x% changes of the previous rate
         */
        private int smoothRate(int rate, int release_rate, int min_rate, int max_rate){
            int new_min_rate = 0;
            int new_max_rate = 0;

            if (phase == MeteringPhase.metering || phase == MeteringPhase.flushing) {
                // it's ok for rate to exceed max_rate
                // it is possible that best_rate = Q_r (best_rate > max_rate) indicating meter off
                // this will cause the meter to start flushing
                new_max_rate = Math.min((int) Q_r, (int) (release_rate * (1 + smoothing_factor)));
                new_min_rate = Math.max(min_rate, (int) (release_rate * (1 - smoothing_factor)));
            }
            // if the meter is off, then turn it on slowly:
            // start no lower than (1 - smoothing_factor) * max_rate
            else {
                new_min_rate = Math.max(min_rate, (int) (max_rate * (1 - smoothing_factor)));
                new_max_rate = (int) Q_r;
            }

            // min rate will always dominate if needed
            return Math.max(new_min_rate, Math.min(rate, new_max_rate));
        }

        private int calcBestRate(double S_ud, double S_rd, double R_d, double weight_ud, double weight_rd, int min_rate, int max_rate) {

            // ignore negative values from detector errors
            S_ud = Math.max(0, S_ud);
            S_rd = Math.max(0, S_rd);

            R_d = Math.max(0, R_d);

            // base case: no metering
            // Q_r should be higher than max_rate
            int best_rate = (int) Q_r;

            // S <= R: everyone can move. Should everyone move?
            if (S_ud + S_rd <= R_d) {
                if (weight_rd < 0 && network.isDownstreamCongested()) {
                    best_rate = min_rate;
                }
                return best_rate;
            }

            // check obj value for no metering
            double best_obj = calcMPObj(weight_ud, weight_rd, S_ud, S_rd, R_d, Q_u, Q_r);

            // brute force line search. Faster than solving nonlinear optimization program.
            int interval_rate = 10;

            // Search from max_rate down, so that max_rate itself is evaluated.
            // A lower rate is chosen only if it is strictly better: ties go to
            // no metering (Q_r), then to the highest rate. Otherwise a rate a few
            // veh/hr below max_rate would be chosen when metering does not matter,
            // causing metering/flushing chatter.
            for (int rate = max_rate; rate >= min_rate; rate -= interval_rate) {

                double obj = calcMPObj(weight_ud, weight_rd, S_ud,
                    Math.min(S_rd, rate * STEP_SECONDS/3600.0), R_d, Q_u, rate);
                // this uses the rate as the capacity for the ramp
                if (obj > best_obj + 1e-9) {
                    best_rate = rate;
                    best_obj = obj;
                }
            }
            return best_rate;
        }

        private double calcMPObj(double w_ud, double w_rd, double S_ud, double S_rd, double R_d, double Q_u, double Q_r) {
            double y_ud = 0;
            double y_rd = 0;

            // uncongested merge case
            if (S_ud + S_rd < R_d) {
                y_ud = S_ud;
                y_rd = S_rd;
            }
            // congested merge case, 2 upstream links
            else {
                double lambda_rd = R_d * Q_r / (Q_u + Q_r);
                y_rd = MergeNode.median(R_d - S_ud, S_rd, lambda_rd);
                y_ud = R_d - y_rd;
            }

            return w_ud * y_ud + w_rd * y_rd;
        }

        private double getRampWeight(long stamp) {
            ramp_queue = getQueueLength(stamp);

            // assume density is equal to K_r, so queue is at end of ramp
            // density behind queue is assumed to be 0
            // evaluate integral from 0 to L of x/L * k
            // integral is piecewise with k either K_r, 0
            // clamp queue to [0, ramp storage]: a negative queue gives a negative
            // weight, and a queue longer than the ramp would reduce the weight
            double end = ramp_length;
            double start = ramp_length - Math.max(0, Math.min(ramp_queue / K_r, ramp_length));

            double integral = (end*end / 2 - start * start / 2) / ramp_length * K_r;

            return integral;
        }


        private double getRampSendingFlow(long stamp) {
            double S_rd = Math.min(Q_r * STEP_SECONDS / 3600.0, getQueueLength(stamp));

            if (S_rd < 0) {
                S_rd = 0;
            }

            return S_rd;
        }

        /** Log a meter event */
        protected void logMeterEvent() {
            long stamp = DetectorImpl.calculateEndTime(PERIOD_MS);

            String dns = meter.getName();
            float ds_den_detected = downstream.station.getDensity(stamp, PERIOD_MS);
            float ds_den_estimated = (float)network.getDownstreamAvgDensity();
            float us_den_detected = upstream.station.getDensity(stamp, PERIOD_MS);
            float us_den_estimated = (float)network.getUpstreamAvgDensity();
            // q_len: the queue control uses (count-based, falling back to
            // the KAdaptive estimate), clamped at 0 as in the ramp weight
            // and sending flow. q_len_from_cc: raw count-based queue
            // (QUEUE count - PASSAGE/MERGE/GREEN count), -1 if unavailable.
            float q_len = Math.max(0, getQueueLength(stamp));
            float q_len_cc = getCCQueueLength(stamp);

            MaxPressureEvent ev = new MaxPressureEvent(
                meter.name, phase.ordinal(),
                getQueueState().ordinal(), q_len, q_len_cc,
                demand_adj, estimateWaitSecs(q_len),
                limit_control.ordinal(), min_rate, release_rate,
                max_rate, dns,
                us_den_detected, us_den_estimated, ds_den_detected, ds_den_estimated,
                (float)upstream_weight, (float)downstream_weight, (float)ramp_weight,
                (float)pressure_ud, (float)pressure_rd,
                (float)R_d, (float)S_ud, (float)S_rd
            );
            BaseObjectImpl.logEvent(ev);
        }

        private int estimateWaitSecs(float q_len) {
            return (int) Math.round(q_len * 3600.0 / release_rate);
        }

        /** Get a string representation of a meter state */
        @Override
        public String toString() {
            return "meter:" + meter.getName() + " rate: " + release_rate;
        }
    }
}
