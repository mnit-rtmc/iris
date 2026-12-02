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
package us.mn.state.dot.tms.server.maxpressure;

import java.util.List;
import us.mn.state.dot.tms.server.MaxPressureAlgorithm;
import static us.mn.state.dot.tms.server.MaxPressureAlgorithm.CTM_DT;
import static us.mn.state.dot.tms.server.MaxPressureAlgorithm.STEP_SECONDS;

/**
 * I need to calculate the density upstream and downstream of the merge point.
 * The merge point is not directly tracked by a detector, but I can find detectors upstream and downstream that are far enough away.
 * To calculate densities, I need a traffic simulation to model the movement of vehicles around the merge area.
 * I'm using cell transmission model for this.
 * @author Michael Levin
 */
public class CTMNetwork {

    protected static final double EPSILON = 1e-6; // catch numerical errors where something is close to 0 but not quite

    public List<SimNode> nodes;
    public List<SimLink> links;

    public MergeNode center_merge; // merge that I am modeling with this sim

    public CTMNetwork(MergeNode center_merge, List<SimNode> nodes, List<SimLink> links){
        this.nodes = nodes;
        this.links = links;

        this.center_merge = center_merge;
    }

    public boolean isDownstreamCongested(){
        return center_merge.out.getDensity() > center_merge.out.getCriticalDensity();
    }

    /** Get the total number of vehicles in the CTM (veh), for testing */
    public double getTotalOccupancy(){
        double total = 0;
        for(SimLink l : links){
            total += l.getOccupancy();
        }
        return total;
    }

    /** Get the number of vehicles in the network from detector counts:
     * cumulative entering minus cumulative exiting (veh), for testing.
     * Compare with getTotalOccupancy to check CTM conservation. */
    public double getDetOccupancy(long stamp, int PER_MS){
        double inc = 0;
        double out = 0;
        for(SimLink l : links){
            if(l instanceof EntranceLink){
                inc += ((EntranceLink)l).getDetCumulativeCount();
            }
            else if(l instanceof ExitLink){
                out += ((ExitLink)l).getDetCumulativeCount();
            }
        }
        return inc - out;
    }

    public double getUpstreamSendingFlow(){
        //return center_merge.inc_mainline.getSendingFlow();

        // Vehicles that could reach the merge in one STEP_SECONDS at free-flow
        // speed: those within v * STEP_SECONDS upstream of the merge (partial
        // cells pro-rated), but no more than the link can discharge in one step.
        double total = 0;

        CTMLink inc = center_merge.inc_mainline;
        double max_out = inc.Q * STEP_SECONDS / 3600.0;
        double rem_len = inc.v * STEP_SECONDS / 3600.0;

        while(inc != null && rem_len > EPSILON){
            for(int i = inc.cells.length-1; i >= 0 && rem_len > EPSILON; i--){
                double frac = Math.min(1.0, rem_len / inc.cell_len);
                total += frac * inc.cells[i].getOccupancy();
                rem_len -= inc.cell_len;
            }
            // continue looking up the mainline
            inc = inc.start.getMainlineIn();
        }

        return Math.min(total, max_out);

    }

    /** Get the number of vehicles on the mainline upstream of the center
     * merge (veh), for testing */
    public double getUpstreamOccupancy(){
        double total = 0;
        CTMLink l = center_merge.inc_mainline;
        while(l != null){
            total += l.getOccupancy();
            l = l.start.getMainlineIn();
        }
        return total;
    }

    /** Get the number of vehicles on the mainline downstream of the center
     * merge (veh), for testing */
    public double getDownstreamOccupancy(){
        double total = 0;
        CTMLink l = center_merge.out;
        while(l != null){
            total += l.getOccupancy();
            l = l.end.getMainlineOut();
        }
        return total;
    }

    /** Get the number of vehicles waiting to merge from the center
     * on-ramp (veh), for testing */
    public double getOnrampOccupancy(){
        return center_merge.inc_ramp.queue;
    }

    public double getDownstreamReceivingFlow(){
        // estimated value of receiving flow * number of CTM time steps

        return center_merge.out.getReceivingFlow() * MaxPressureAlgorithm.STEP_SECONDS / MaxPressureAlgorithm.CTM_DT;
    }

    public int getDownstreamLanes(){
        return center_merge.out.lanes;
    }

    public int getUpstreamLanes(){
        return center_merge.inc_mainline.lanes;
    }

    public double getDownstreamAvgDensity(){
        return center_merge.out.getAvgDensity();
    }

    public double getUpstreamAvgDensity(){
        return center_merge.inc_mainline.getAvgDensity();
    }

    // calculate max-pressure weight for incoming link
    public double getUpstreamWeight(boolean print){

        double look_len = center_merge.inc_mainline.v * MaxPressureAlgorithm.STEP_SECONDS / 3600.0; // this could be (should be) less than link length
        // remaining length to evaluate
        double rem_len = look_len;

        double output = 0;

        CTMLink link = center_merge.inc_mainline;

        outer: do{

            for(int i = link.cells.length-1; i >= 0; i--){
                double end = rem_len;
                double start = Math.max(0, rem_len - link.cell_len); // in case look_len is not divisible by cell_len

                // integrate x/L * k dx from start to end
                double k = link.cells[i].getDensity();

                double integral = (end*end / 2 - start*start / 2) / look_len * k;

                output += integral;

                rem_len -= link.cell_len;

                // stop when we have evaluated the entire length
                if(rem_len <= EPSILON){
                    break outer;
                }

            }

            if(rem_len <= EPSILON){
                break;
            }
            else{
                link = link.start.getMainlineIn();
            }
        }
        while(link != null);

        return output;
    }

    // calculate max-pressure weight for downstream link
    public double getDownstreamWeight(boolean print){

        double look_len = center_merge.out.v * MaxPressureAlgorithm.STEP_SECONDS / 3600.0; // this could be (should be) less than link length

        double carry_len = 0;

        double output = 0;

        CTMLink link = center_merge.out;

        outer: do{
            for(int i = 0; i < link.cells.length; i++){
                double start = link.cell_len * i + carry_len;
                double end = Math.min(link.cell_len * (i+1) + carry_len, look_len);

                // integrate (L-x)/L * k dx from start to end
                // = [Lx - x^2/2] / L * k = x * k - x^2/2/L * k
                double k = link.cells[i].getDensity();
                double integral = (end - start) * k - (end*end/2 - start*start/2) / look_len * k;

                output += integral;

                // stop after reaching look_len
                if(look_len - (link.cell_len * (i+1) + carry_len) <= CTMNetwork.EPSILON){
                    break outer;
                }

            }

            // if we have to go to the next link, then the starting point is farther
            carry_len += link.cells.length * link.cell_len;

            if(look_len - carry_len > EPSILON){
                link = link.end.getMainlineOut();
            }
        }
        while(link != null);

        return output;
    }

    /** Correct the cells at the upstream and downstream stations toward the
     * densities those stations measured. The CTM is otherwise driven only by
     * counts, so count errors would accumulate without bound.
     * @param alpha Weight on the measurement: 0 = no correction,
     *              1 = replace the cell density with the measured density. */
    public void correctBoundaryDensities(long stamp, int per_ms, double alpha){
        for(SimLink l : links){
            if(l instanceof EntranceLink && l.end instanceof SeriesNode){
                // network entrance at the upstream station
                CTMLink first = l.end.getMainlineOut();
                if(first != null){
                    nudge(first, first.cells[0],
                        ((EntranceLink)l).det.getDensity(stamp, per_ms), alpha);
                }
            }
            else if(l instanceof ExitLink && l.start instanceof SeriesNode){
                // network exit at the downstream station
                CTMLink last = l.start.getMainlineIn();
                if(last != null){
                    nudge(last, last.cells[last.cells.length-1],
                        ((ExitLink)l).det.getDensity(stamp, per_ms), alpha);
                }
            }
        }
    }

    /** Move a cell's occupancy toward a measured density.
     * @param k measured density (veh/mile/lane); negative means missing */
    private void nudge(CTMLink link, Cell cell, double k, double alpha){
        if(k < 0){
            return;
        }
        double target = Math.min(k * link.lanes * link.cell_len, cell.getMaxOccupancy());
        cell.addOccupancy(alpha * (target - cell.getOccupancy()));
    }

    public String toString(){
        // print network for testing purposes
        String after_merge = "";
        String before_merge = "";

        SimNode curr = center_merge.getMainlineIn().start;

        while(curr != null){
            SimLink prev = curr.getMainlineIn();

            before_merge = "\t"+curr.toString()+"\n"+before_merge;

            if(prev != null){
                curr = prev.start;
            }
            else{
                break;
            }
        }

        after_merge = "\t center "+center_merge.toString();

        curr = center_merge.getMainlineOut().end;

        while(curr != null){
            SimLink next = curr.getMainlineOut();

            after_merge = after_merge+"\n"+"\t"+curr.toString();

            if(next != null){
                curr = next.end;
            }
            else{
                break;
            }
        }

        return before_merge+after_merge;
    }
     /**
    * This updates the CTM model for the last time step (defined by STEP_SECONDS)
    * This may involve multiple CTM time steps of simulation, defined by CTM_DT
    */
   public void simulateLastTimestep(long stamp, int PERIOD_MS){
        int num_steps = (int)Math.round(STEP_SECONDS / CTM_DT);

        for(SimLink l : links){
            l.prepare(stamp, PERIOD_MS);
        }

        double ent = 0;
        double exit = 0;

        for(int i = 0; i < num_steps; i++){
            for(SimLink l : links){
                l.step();
            }

            for(SimNode n : nodes){
                n.step();
            }

            for(SimLink l : links){
                l.update();
            }

        }

        // clean up process
        // 1) propagate excess removed flow backwards
        // 2) move excess entering flow to mainline if possible

        // 0 link should be downstream link
        // ExitLink propagateExcessRemovedFlow ignores passed number
        links.get(0).propagateExcessRemovedFlow(0);

        for(SimLink l : links){
            if(l instanceof EntranceLink){
                ((EntranceLink)l).propagateExcessAddedFlow();
            }
        }
   }

}
