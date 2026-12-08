import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GridLayout;
import java.util.List;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

/**
 * Swing form for the Asia Pacific Airport simulation.
 *
 * Run THIS class (not AsiaPacificAirport) to see the form.
 *
 * Thread-safety rules for the GUI:
 *  - The simulation threads never touch Swing components. They only write to
 *    thread-safe state (ATC snapshot under lock, volatile fields, atomics) and
 *    to the log, whose lines are handed to the GUI with invokeLater().
 *  - All Swing components are updated on the Event Dispatch Thread (EDT), either
 *    from invokeLater() (log lines) or from a javax.swing.Timer (state panel).
 *  - The simulation is started in its own threads, so the form never freezes.
 */
public class AirportGUI extends JFrame {

    private static final Color FREE = new Color(198, 239, 206);   // green
    private static final Color BUSY = new Color(255, 224, 178);   // orange
    private static final Color ALERT = new Color(255, 199, 206);  // red

    private final JLabel[] gateLabels = new JLabel[AsiaPacificAirport.NUM_GATES];
    private final JLabel runwayLabel = newCard();
    private final JLabel truckLabel = newCard();
    private final JLabel queueLabel = newCard();
    private final JLabel statsLabel = new JLabel(" ");
    private final JTextArea logArea = new JTextArea();
    private final JButton startButton = new JButton("Start simulation");
    private final Timer refreshTimer;

    private volatile AsiaPacificAirport.Airport airport;
    private volatile AsiaPacificAirport.ATC atc;
    private volatile boolean running = false;
    private volatile long endTime = 0;

    public AirportGUI() {
        super("Asia Pacific Airport - ATC Simulation");
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setLayout(new BorderLayout(8, 8));

        // ---- header with the start button ----
        JPanel header = new JPanel(new BorderLayout());
        JLabel title = new JLabel("Asia Pacific Airport - live status", SwingConstants.LEFT);
        title.setFont(title.getFont().deriveFont(Font.BOLD, 18f));
        header.add(title, BorderLayout.CENTER);
        startButton.addActionListener(e -> startSimulation());
        header.add(startButton, BorderLayout.EAST);

        // ---- status cards: 3 gates, runway, refuelling truck, circle queue ----
        JPanel status = new JPanel(new GridLayout(2, 3, 8, 8));
        for (int i = 0; i < gateLabels.length; i++) {
            gateLabels[i] = newCard();
            status.add(gateLabels[i]);
        }
        status.add(runwayLabel);
        status.add(truckLabel);
        status.add(queueLabel);
        status.setPreferredSize(new Dimension(900, 190));

        JPanel top = new JPanel(new BorderLayout(8, 8));
        top.setBorder(BorderFactory.createEmptyBorder(8, 8, 0, 8));
        top.add(header, BorderLayout.NORTH);
        top.add(status, BorderLayout.CENTER);

        // ---- log (same lines as the console, each prefixed with the thread name) ----
        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JScrollPane scroll = new JScrollPane(logArea);
        scroll.setBorder(BorderFactory.createTitledBorder("Event log (thread name: message)"));

        statsLabel.setBorder(BorderFactory.createEmptyBorder(4, 10, 6, 10));
        statsLabel.setFont(statsLabel.getFont().deriveFont(Font.BOLD));

        add(top, BorderLayout.NORTH);
        add(scroll, BorderLayout.CENTER);
        add(statsLabel, BorderLayout.SOUTH);
        setSize(980, 700);
        setLocationRelativeTo(null);

        // The state panel is refreshed on the EDT every 150 ms
        refreshTimer = new Timer(150, e -> refresh());
        refreshTimer.start();
        resetCards();
    }

    private static JLabel newCard() {
        JLabel l = new JLabel("", SwingConstants.CENTER);
        l.setOpaque(true);
        l.setFont(l.getFont().deriveFont(Font.PLAIN, 13f));
        l.setBorder(BorderFactory.createLineBorder(Color.GRAY));
        return l;
    }

    private static void setCard(JLabel label, String title, String text, Color color) {
        label.setText("<html><div style='text-align:center'><b>" + title + "</b><br>" + text + "</div></html>");
        label.setBackground(color);
    }

    private void resetCards() {
        for (int i = 0; i < gateLabels.length; i++) setCard(gateLabels[i], "Gate " + (i + 1), "Free", FREE);
        setCard(runwayLabel, "Runway", "Free", FREE);
        setCard(truckLabel, "Refuelling truck", "Free", FREE);
        setCard(queueLabel, "Circle queue", "empty", FREE);
        statsLabel.setText("Press \"Start simulation\" to begin.");
    }

    // ---------------------------------------------------------------- start

    private void startSimulation() {
        startButton.setEnabled(false);
        logArea.setText("");
        resetCards();

        // Every log line is copied to the text area (on the EDT)
        AsiaPacificAirport.LOG_SINK = line -> SwingUtilities.invokeLater(() -> {
            logArea.append(line + "\n");
            logArea.setCaretPosition(logArea.getDocument().getLength());
        });

        AsiaPacificAirport.START = System.currentTimeMillis();
        final AsiaPacificAirport.Airport ap = new AsiaPacificAirport.Airport();
        final AsiaPacificAirport.ATC controller = new AsiaPacificAirport.ATC(ap);
        final AsiaPacificAirport.Generator generator = new AsiaPacificAirport.Generator(ap, controller);
        airport = ap;
        atc = controller;
        endTime = 0;
        running = true;

        controller.start();
        generator.start();

        // Small helper thread: waits for the end of the simulation without blocking the EDT
        new Thread(() -> {
            try {
                generator.join();
                controller.join();
                for (AsiaPacificAirport.Plane p : generator.planes) p.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            endTime = System.currentTimeMillis();
            running = false;
            SwingUtilities.invokeLater(() -> {
                refresh();
                startButton.setText("Restart simulation");
                startButton.setEnabled(true);
            });
        }, "GUI-Monitor").start();
    }

    // -------------------------------------------------------------- refresh

    /** Runs on the EDT: copies the current airport state into the cards. */
    private void refresh() {
        AsiaPacificAirport.ATC controller = atc;
        AsiaPacificAirport.Airport ap = airport;
        if (controller == null || ap == null) return;

        AsiaPacificAirport.Snapshot s = controller.snapshot();
        for (int i = 0; i < gateLabels.length; i++) {
            if (s.gates[i] == null) setCard(gateLabels[i], "Gate " + (i + 1), "Free", FREE);
            else setCard(gateLabels[i], "Gate " + (i + 1), s.gates[i], BUSY);
        }

        String runway = ap.runwayHolder;
        if (runway == null) setCard(runwayLabel, "Runway", "Free", FREE);
        else setCard(runwayLabel, "Runway", runway, ALERT);

        String truck = ap.truckHolder;
        if (truck == null) setCard(truckLabel, "Refuelling truck", "Free", FREE);
        else setCard(truckLabel, "Refuelling truck", "Refuelling " + truck, BUSY);

        List<String> waiting = s.waiting;
        if (waiting.isEmpty()) {
            setCard(queueLabel, "Circle queue", "empty", FREE);
        } else {
            boolean emergency = false;
            StringBuilder sb = new StringBuilder();
            for (String w : waiting) {
                if (sb.length() > 0) sb.append("<br>");
                sb.append(w);
                if (w.contains("EMERGENCY")) emergency = true;
            }
            setCard(queueLabel, "Circle queue (" + waiting.size() + ")", sb.toString(), emergency ? ALERT : BUSY);
        }

        long end = running ? System.currentTimeMillis() : endTime;
        double seconds = (end - AsiaPacificAirport.START) / 1000.0;
        statsLabel.setText(String.format(
                "On ground: %d/%d   |   Planes served: %d/%d   |   Passengers boarded: %d   |   Disembarked: %d   |   Time: %.1f s%s",
                s.onGround, AsiaPacificAirport.MAX_ON_GROUND,
                ap.planesServed.get(), AsiaPacificAirport.TOTAL_PLANES,
                ap.passengersBoarded.get(), ap.passengersDisembarked.get(),
                seconds, running ? "" : "   (finished - see sanity checks in the log)"));
    }

    // ----------------------------------------------------------------- main


}
