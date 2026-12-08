import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.*;

public class AsiaPacificAirport {

    // ======================= CONFIGURATION =======================
    static final int MAX_ON_GROUND = 3;      // planes allowed on the grounds (runway included)
    static final int NUM_GATES = 3;
    static final int TOTAL_PLANES = 8;
    static final int MAX_PASSENGERS = 50;    // per plane
    static final int EMERGENCY_PLANE_ID = 6;
    // true  = every passenger prints a line (very verbose)
    // false = only first and last passenger of each group print a line
    static final boolean LOG_EVERY_PASSENGER = false;

    static final Random rand = new Random(); // java.util.Random is thread-safe
    static volatile long START = System.currentTimeMillis();   // reset by the GUI on restart
    /** Optional listener that receives every log line (used by the GUI). */
    static volatile java.util.function.Consumer<String> LOG_SINK = null;
    private static final Object LOG_LOCK = new Object();

    // ======================= HELPERS =======================

    /** Thread-safe output. The thread name is taken from the CURRENT thread,
     *  so a thread can never print on behalf of another one. */
    static void log(String msg) {
        synchronized (LOG_LOCK) {
            double t = (System.currentTimeMillis() - START) / 1000.0;
            String line = String.format("[%6.2fs] %-14s: %s", t, Thread.currentThread().getName(), msg);
            System.out.println(line);
            java.util.function.Consumer<String> sink = LOG_SINK;
            if (sink != null) sink.accept(line);   // GUI copy of the same line
        }
    }

    /** Simulates an activity that takes some time. */
    static void work(long ms) throws InterruptedException {
        Thread.sleep(ms);
    }

    // ======================= SHARED AIRPORT RESOURCES =======================

    static class Airport {
        /** The only runway: 1 permit, fair so planes use it in arrival order. */
        final Semaphore runway = new Semaphore(1, true);
        /** The only refuelling truck: mutual exclusion. */
        final ReentrantLock fuelTruck = new ReentrantLock(true);

        // Safety monitors: must never be violated
        final AtomicInteger runwayUsers = new AtomicInteger();
        final AtomicInteger truckUsers = new AtomicInteger();
        final AtomicInteger violations = new AtomicInteger();

        // Statistics (thread-safe)
        final AtomicInteger planesServed = new AtomicInteger();
        final AtomicInteger passengersDisembarked = new AtomicInteger();
        final AtomicInteger passengersBoarded = new AtomicInteger();
        final ConcurrentLinkedQueue<Long> waitTimesMs = new ConcurrentLinkedQueue<>();

        // Who is using the runway / truck right now (read by the GUI only)
        volatile String runwayHolder = null;
        volatile String truckHolder = null;
    }

    // ======================= LANDING REQUEST =======================

    /** A plane waiting for landing clearance. Emergency first, then FIFO. */
    static class LandingRequest implements Comparable<LandingRequest> {
        final Plane plane;
        final boolean emergency;
        long seq;                                   // arrival order
        boolean informed = false;                   // has the ATC already answered "hold"?
        volatile int gate;                          // gate given by ATC
        final CountDownLatch granted = new CountDownLatch(1); // released when cleared to land

        LandingRequest(Plane plane, boolean emergency) {
            this.plane = plane;
            this.emergency = emergency;
        }

        @Override
        public int compareTo(LandingRequest o) {
            if (emergency != o.emergency) return emergency ? -1 : 1;
            return Long.compare(seq, o.seq);
        }
    }

    // ======================= GUI SNAPSHOT =======================

    /** Read-only copy of the airport state, used by the GUI. */
    static class Snapshot {
        final String[] gates;          // null = gate empty, otherwise "Plane N - stage"
        final int onGround;
        final List<String> waiting;    // planes in the circle queue, in landing order

        Snapshot(String[] gates, int onGround, List<String> waiting) {
            this.gates = gates;
            this.onGround = onGround;
            this.waiting = waiting;
        }
    }

    // ======================= AIR TRAFFIC CONTROLLER =======================

    static class ATC extends Thread {
        private final Airport airport;
        private final ReentrantLock lock = new ReentrantLock(true);
        private final Condition changed = lock.newCondition();   // "something changed" signal
        private final PriorityQueue<LandingRequest> queue = new PriorityQueue<>();
        private final Plane[] gates = new Plane[NUM_GATES + 1];  // index 1..NUM_GATES, null = empty
        private int onGround = 0;
        private int maxOnGround = 0;
        private int departed = 0;
        private long seqCounter = 0;

        ATC(Airport airport) {
            super("ATC");
            this.airport = airport;
        }

        // ---------- methods called BY PLANE THREADS (they never print here) ----------

        /** Plane asks for clearance and blocks until the ATC grants it. Returns the gate number. */
        int requestLanding(Plane p) throws InterruptedException {
            LandingRequest r = new LandingRequest(p, p.emergency);
            lock.lock();
            try {
                r.seq = seqCounter++;
                queue.add(r);
                changed.signalAll();          // wake up the ATC
            } finally {
                lock.unlock();
            }
            r.granted.await();                // blocked until cleared
            return r.gate;
        }

        /** Plane frees its gate when it undocks. */
        void releaseGate(int gate) {
            lock.lock();
            try {
                gates[gate] = null;
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        /** Plane has finished take-off: its ground slot is free again. */
        void planeDeparted() {
            lock.lock();
            try {
                onGround--;
                departed++;
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        /** Used by the Generator: wait until n planes are queued (or timeout). */
        boolean awaitWaitingPlanes(int n, long timeoutMs) throws InterruptedException {
            long nanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            lock.lock();
            try {
                while (queue.size() < n) {
                    if (nanos <= 0) return false;
                    nanos = changed.awaitNanos(nanos);
                }
                return true;
            } finally {
                lock.unlock();
            }
        }

        /** Consistent snapshot of the ATC state for the GUI (taken under the lock). */
        Snapshot snapshot() {
            lock.lock();
            try {
                String[] g = new String[NUM_GATES];
                for (int i = 1; i <= NUM_GATES; i++) {
                    g[i - 1] = (gates[i] == null) ? null : "Plane " + gates[i].id + " - " + gates[i].stage;
                }
                List<LandingRequest> sorted = new ArrayList<>(queue);
                Collections.sort(sorted);
                List<String> waiting = new ArrayList<>();
                for (LandingRequest r : sorted) {
                    waiting.add("Plane " + r.plane.id + (r.emergency ? " (EMERGENCY)" : ""));
                }
                return new Snapshot(g, onGround, waiting);
            } finally {
                lock.unlock();
            }
        }

        // ---------- ATC thread ----------

        @Override
        public void run() {
            log("ATC on duty. Ground capacity = " + MAX_ON_GROUND + " planes, gates = " + NUM_GATES
                    + ", 1 runway, 1 refuelling truck.");
            lock.lock();
            try {
                while (departed < TOTAL_PLANES) {
                    LandingRequest head = queue.peek();   // emergency planes are always at the head
                    int gate = freeGate();
                    if (head != null && onGround < MAX_ON_GROUND && gate > 0) {
                        queue.poll();
                        gates[gate] = head.plane;          // reserve the gate now (no waiting area)
                        onGround++;
                        maxOnGround = Math.max(maxOnGround, onGround);
                        if (onGround > MAX_ON_GROUND) airport.violations.incrementAndGet();
                        head.gate = gate;
                        String name = "Plane " + head.plane.id;
                        if (head.emergency) {
                            log(name + ": EMERGENCY PRIORITY - cleared to land immediately, "
                                    + (queue.isEmpty() ? "" : queue.size() + " waiting plane(s) must wait. ")
                                    + "Proceed to Gate " + gate + ". [ground " + onGround + "/" + MAX_ON_GROUND + "]");
                        } else {
                            log(name + ": Permission granted. Land and proceed to Gate " + gate
                                    + ". [ground " + onGround + "/" + MAX_ON_GROUND + "]");
                        }
                        head.granted.countDown();          // wake up the plane
                        continue;
                    }
                    announceHold();
                    changed.await();                       // sleep until something changes
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
            }
            finalReport();
        }

        /** Tells every newly queued plane to hold (called with the lock held). */
        private void announceHold() {
            for (LandingRequest r : queue) {
                if (!r.informed) {
                    r.informed = true;
                    if (r.emergency) {
                        log("MAYDAY received from Plane " + r.plane.id + "! Emergency acknowledged: "
                                + "it will land first as soon as a ground slot is free.");
                    } else {
                        log("Plane " + r.plane.id + ": Airport full (ground " + onGround + "/" + MAX_ON_GROUND
                                + "). Please wait and join the circle queue.");
                    }
                }
            }
        }

        private int freeGate() {
            for (int g = 1; g <= NUM_GATES; g++) if (gates[g] == null) return g;
            return 0;
        }

        /** Sanity checks and statistics, printed by the ATC when all planes have left. */
        private void finalReport() {
            log("================ END OF SIMULATION - SANITY CHECKS ================");
            boolean gatesEmpty = true;
            for (int g = 1; g <= NUM_GATES; g++) if (gates[g] != null) gatesEmpty = false;
            check("All gates are empty", gatesEmpty);
            check("No plane left on the grounds", onGround == 0);
            check("Runway is free", airport.runway.availablePermits() == 1);
            check("Refuelling truck is free", !airport.fuelTruck.isLocked());
            check("No plane is still waiting to land", queue.isEmpty());
            check("Never more than " + MAX_ON_GROUND + " planes on the grounds (max seen: " + maxOnGround + ")",
                    maxOnGround <= MAX_ON_GROUND);
            check("No two planes ever on the runway / truck at the same time", airport.violations.get() == 0);
            check("All " + TOTAL_PLANES + " planes were served", airport.planesServed.get() == TOTAL_PLANES);

            long min = Long.MAX_VALUE, max = 0, sum = 0;
            int n = 0;
            for (long w : airport.waitTimesMs) {
                min = Math.min(min, w);
                max = Math.max(max, w);
                sum += w;
                n++;
            }
            log("================ STATISTICS ================");
            log("Waiting time (request -> landing clearance): min = " + (n == 0 ? 0 : min) + " ms, avg = "
                    + (n == 0 ? 0 : sum / n) + " ms, max = " + max + " ms");
            log("Planes served          : " + airport.planesServed.get());
            log("Passengers disembarked : " + airport.passengersDisembarked.get());
            log("Passengers boarded     : " + airport.passengersBoarded.get());
        }

        private void check(String description, boolean ok) {
            log("[" + (ok ? "PASS" : "FAIL") + "] " + description);
        }
    }

    // ======================= PLANE (PILOT) =======================

    static class Plane extends Thread {
        final int id;
        final boolean emergency;
        private final Airport airport;
        private final ATC atc;
        volatile String stage = "Approaching";   // current activity, shown by the GUI
        private final int arrivingPassengers = 20 + rand.nextInt(MAX_PASSENGERS - 19);   // 20..50
        private final int boardingPassengers = 20 + rand.nextInt(MAX_PASSENGERS - 19);   // 20..50

        Plane(int id, boolean emergency, Airport airport, ATC atc) {
            super("Plane-" + id);
            this.id = id;
            this.emergency = emergency;
            this.airport = airport;
            this.atc = atc;
        }

        @Override
        public void run() {
            try {
                // 1. Ask for landing clearance (blocks until the ATC answers)
                if (emergency) {
                    log("MAYDAY MAYDAY! Fuel shortage, requesting EMERGENCY landing! (" + arrivingPassengers + " passengers)");
                } else {
                    log("Requesting permission to land. (" + arrivingPassengers + " passengers)");
                }
                stage = "Waiting for clearance";
                long t0 = System.nanoTime();
                int gate = atc.requestLanding(this);
                long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                airport.waitTimesMs.add(waited);
                log("Clearance received after waiting " + waited + " ms. Assigned Gate " + gate + ".");

                // 2. Land, coast to the gate and dock
                stage = "Landing";
                useRunway("landing", 700);
                stage = "Coasting to gate";
                log("Landed, vacating the runway and coasting to Gate " + gate + ".");
                work(500);
                stage = "Docking";
                log("Docking at Gate " + gate + ".");
                work(400);

                // 3. Services at the gate
                serviceAtGate();

                // 4. Undock, free the gate, coast to the runway and take off
                stage = "Undocking";
                log("Undocking from Gate " + gate + ".");
                work(400);
                atc.releaseGate(gate);
                stage = "Coasting to runway";
                log("Gate " + gate + " released. Coasting to the runway.");
                work(500);
                stage = "Taking off";
                useRunway("take-off", 700);
                stage = "Departed";
                log("Airborne, leaving the airport. Goodbye!");
                airport.planesServed.incrementAndGet();
                atc.planeDeparted();           // frees the ground slot (last action of the plane)
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /** Uses the (single) runway. Semaphore(1) guarantees mutual exclusion. */
        private void useRunway(String activity, long ms) throws InterruptedException {
            if (airport.runway.availablePermits() == 0) log("Runway busy, waiting my turn for " + activity + ".");
            airport.runway.acquire();
            try {
                if (airport.runwayUsers.incrementAndGet() > 1) airport.violations.incrementAndGet();
                airport.runwayHolder = "Plane " + id + " (" + activity + ")";
                log("On the runway: " + activity + ".");
                work(ms);
            } finally {
                airport.runwayHolder = null;
                airport.runwayUsers.decrementAndGet();
                airport.runway.release();
            }
        }

        /** Disembark -> (cleaning || supplies || refuelling) -> embark. */
        private void serviceAtGate() throws InterruptedException {
            // a) passengers get off (many passenger threads in parallel)
            stage = "Disembarking";
            passengers(false, arrivingPassengers);
            log("All " + arrivingPassengers + " passengers have disembarked.");

            // b) three ground-crew threads work at the same time; the pilot waits on a latch
            stage = "Cleaning / supplies / refuelling";
            CountDownLatch crewDone = new CountDownLatch(3);
            new Thread(() -> {
                try {
                    log("Cleaning the cabin of Plane " + id + "...");
                    work(1000);
                    log("Cabin cleaned.");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    crewDone.countDown();
                }
            }, "Cleaner-P" + id).start();

            new Thread(() -> {
                try {
                    log("Refilling supplies (food, water) of Plane " + id + "...");
                    work(800);
                    log("Supplies refilled.");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    crewDone.countDown();
                }
            }, "Supplier-P" + id).start();

            new Thread(() -> {
                try {
                    log("Requesting the refuelling truck for Plane " + id + (airport.fuelTruck.isLocked() ? " (truck busy, waiting)." : "."));
                    airport.fuelTruck.lock();                // only 1 truck: exclusive
                    try {
                        if (airport.truckUsers.incrementAndGet() > 1) airport.violations.incrementAndGet();
                        airport.truckHolder = "Plane " + id;
                        log("Refuelling Plane " + id + " (truck in use)...");
                        work(1000);
                        log("Refuelling done, truck released.");
                    } finally {
                        airport.truckHolder = null;
                        airport.truckUsers.decrementAndGet();
                        airport.fuelTruck.unlock();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    crewDone.countDown();
                }
            }, "FuelCrew-P" + id).start();

            crewDone.await();
            log("Cleaning, supplies and refuelling finished. Boarding can start.");

            // c) new passengers embark
            stage = "Boarding";
            passengers(true, boardingPassengers);
            log("All " + boardingPassengers + " passengers have boarded. Ready to leave.");
        }

        /** Creates one thread per passenger and waits until all of them are done. */
        private void passengers(boolean boarding, int count) throws InterruptedException {
            CountDownLatch done = new CountDownLatch(count);
            for (int k = 1; k <= count; k++) {
                final int n = k;
                new Thread(() -> {
                    try {
                        work(100 + rand.nextInt(500));       // walking time
                        if (boarding) airport.passengersBoarded.incrementAndGet();
                        else airport.passengersDisembarked.incrementAndGet();
                        if (LOG_EVERY_PASSENGER || n == 1 || n == count) {
                            log("I'm " + (boarding ? "boarding" : "leaving") + " Plane " + id
                                    + " now. (passenger " + n + "/" + count + ")");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                }, "Passenger-P" + id + "-" + n).start();
            }
            done.await();
        }
    }

    // ======================= PLANE GENERATOR =======================

    static class Generator extends Thread {
        private final Airport airport;
        private final ATC atc;
        final List<Plane> planes = new ArrayList<>();

        Generator(Airport airport, ATC atc) {
            super("Generator");
            this.airport = airport;
            this.atc = atc;
        }

        @Override
        public void run() {
            try {
                for (int id = 1; id <= TOTAL_PLANES; id++) {
                    boolean emergency = (id == EMERGENCY_PLANE_ID);
                    if (emergency) {
                        // Congested scenario: wait until 2 planes are already waiting to land
                        boolean ok = atc.awaitWaitingPlanes(2, 15000);
                        log(ok ? "Congestion reached: 2 planes are waiting to land. A low-fuel plane now arrives."
                                : "Timeout waiting for congestion; releasing the low-fuel plane anyway.");
                    }
                    Plane p = new Plane(id, emergency, airport, atc);
                    planes.add(p);
                    log("Plane " + id + " enters the airspace" + (emergency ? " (LOW FUEL)." : "."));
                    p.start();
                    if (id < TOTAL_PLANES) {
                        // A new plane every 0, 1 or 2 seconds (scenario burst for the first planes)
                        work(id < EMERGENCY_PLANE_ID ? rand.nextInt(1000) : rand.nextInt(2000));
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ======================= MAIN =======================

    /*public static void main(String[] args) throws InterruptedException {
        Thread.currentThread().setName("Main");
        log("Asia Pacific Airport simulation starts.");
        Airport airport = new Airport();
        ATC atc = new ATC(airport);
        Generator generator = new Generator(airport, atc);
        atc.start();
        generator.start();

        generator.join();
        atc.join();                                  // ATC ends after the final report
        for (Plane p : generator.planes) p.join();
        log("Simulation finished in " + (System.currentTimeMillis() - START) / 1000.0 + " s.");
    }*/
}
