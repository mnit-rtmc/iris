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

import java.io.PrintStream;
import java.util.TreeMap;
import static us.mn.state.dot.tms.server.Constants.MISSING_DATA;
import us.mn.state.dot.tms.server.MaxPressureAlgorithm;
import us.mn.state.dot.tms.server.SamplerSet;
import us.mn.state.dot.tms.server.VehicleSampler;

/**
 * I need to track cumulative counts. This is a wrapper around a VehicleSampler to avoid changing that.
 * @author Michael Levin
 */
public class SimpleCCSamplerSet implements VehicleSampler {

    private SamplerSet sampler;

    private int count;
    private long last_update;

    public SimpleCCSamplerSet(SamplerSet s, long stamp){
        sampler = s;
        count = 0;
        last_update = stamp;
    }

    public void log(long stamp, int per_ms){
        if(MaxPressureAlgorithm.ALG_LOG.isOpen()){
            MaxPressureAlgorithm.ALG_LOG.log(stamp+" "+count);
        }
    }

    // this may be asked for historical counts, and those counts need to be stored and retrieved
    // this may be non-integer due to interpolation
    public double getCumulativeCount(long stamp, int per_ms){
        if (stamp > last_update){
            while (stamp - last_update > 0){
                last_update += per_ms;
                int passed = getVehCount(last_update, per_ms);
                if (passed < 0) {
                    passed = 0;
                }
                count += passed;
            }
        }
        return count;
    }

    public int getVehCount(long stamp, int per_ms) {
        int count = 0;
        int n_count = 0;
        for (VehicleSampler vs: sampler.samplers) {
            int c = vs.getVehCount(stamp, per_ms);
            if (c >= 0) {
                count += c;
                n_count++;
            }
        }
        return (n_count > 0)
              ? Math.round((float) count * sampler.samplers.size() / n_count)
              : MISSING_DATA;
    }

    public float getSpeed(long stamp, int per_ms) {
        return sampler.getSpeed(stamp, per_ms);
    }

    public float getMaxOccupancy(long stamp, int per_ms) {
        return sampler.getMaxOccupancy(stamp, per_ms);
    }

    public float getOccupancy(long stamp, int per_ms) {
        return sampler.getOccupancy(stamp, per_ms);
    }

    public float getDensity(long stamp, int per_ms) {
        return sampler.getDensity(stamp, per_ms);
    }

    public int getFlow(long stamp, int per_ms) {
        return sampler.getFlow(stamp, per_ms);
    }

    public boolean isPerfect() {
        return sampler.isPerfect();
    }

    /** Check if there are no detectors in this set */
    public boolean isEmpty() {
        return sampler.size() == 0;
    }

    public String toString(){
        return sampler.toString();
    }
}
