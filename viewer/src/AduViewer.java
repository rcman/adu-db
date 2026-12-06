import com.formdev.flatlaf.FlatDarkLaf;
import com.formdev.flatlaf.FlatLaf;

import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.*;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.sql.*;
import java.text.NumberFormat;
import java.util.*;
import java.util.List;
import java.util.function.Consumer;

/**
 * Desktop viewer for data/adu.db (built by scripts/build_db.py).
 * Tabs: Videos, Performers, Studios, Tags, Search terms. Read-only, except for gender
 * corrections made in the Performers tab (stored in performer_overrides).
 */
public class AduViewer extends JFrame {

    private final Connection db;
    private final Path webDir;
    private final JTabbedPane tabs = new JTabbedPane();
    private DataTable videoTable;
    private PeopleFinder peopleFinder;
    private final Map<String, DataTable> masters = new HashMap<>();
    private final Map<String, JTextField> masterSearch = new HashMap<>();
    private DataTable lastMaster;
    private JTextField lastSearch;

    /** NSFW filter: while on (the default at start-up) no image is loaded or shown anywhere. */
    static volatile boolean hideImages = true;
    /** Things that show an image outside a table, to redraw when the NSFW filter changes
     *  or when images finish loading in the background. Run on the Swing thread. */
    private static final List<Runnable> imageRefreshers = new ArrayList<>();
    static void onImagesChanged(Runnable r) { imageRefreshers.add(r); }
    private final JToggleButton nsfw = new JToggleButton("NSFW filter: on", true);
    static final String HIDDEN_TEXT = "Images hidden (NSFW filter on)";

    public static void main(String[] args) throws Exception {
        Path dbPath = findDatabase(args.length > 0 ? args[0] : null);
        if (dbPath == null) System.exit(1);
        Path web = args.length > 1 ? Path.of(args[1]).toAbsolutePath()
                : dbPath.getParent().resolveSibling("web");          // <project>/data/adu.db -> <project>/web
        // a file: URI (not a bare path) so Windows drive letters, backslashes and spaces work
        Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toUri() + "?mode=ro");
        SwingUtilities.invokeLater(() -> {
            Theme.install();
            new AduViewer(c, web).setVisible(true);
        });
    }

    /** The database to open: the path given, else data/adu.db in or above the working folder or the
     *  program's own folder (handy when double-clicked), else the last one chosen, else ask. */
    static Path findDatabase(String given) {
        if (given != null) {
            Path p = Path.of(given).toAbsolutePath();
            if (Files.isRegularFile(p)) return p;
            JOptionPane.showMessageDialog(null, "Database not found:\n" + p, "AduViewer", JOptionPane.ERROR_MESSAGE);
            return null;
        }
        java.util.prefs.Preferences prefs = java.util.prefs.Preferences.userNodeForPackage(AduViewer.class);
        List<Path> starts = new ArrayList<>(List.of(Path.of("").toAbsolutePath()));
        try {
            starts.add(Path.of(AduViewer.class.getProtectionDomain().getCodeSource().getLocation().toURI()));
        } catch (Exception ignored) { }
        for (Path start : starts)
            for (Path d = start; d != null; d = d.getParent()) {
                Path p = d.resolve("data").resolve("adu.db");
                if (Files.isRegularFile(p)) return p;
            }
        String last = prefs.get("database", null);
        if (last != null && Files.isRegularFile(Path.of(last))) return Path.of(last);

        Theme.install();
        JOptionPane.showMessageDialog(null, "Couldn't find data/adu.db next to the program.\n"
                + "Choose the database file (build it with scripts/build_db.py).", "AduViewer",
                JOptionPane.INFORMATION_MESSAGE);
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Open adu.db");
        fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("SQLite database (*.db)", "db"));
        if (fc.showOpenDialog(null) != JFileChooser.APPROVE_OPTION) return null;
        Path p = fc.getSelectedFile().toPath().toAbsolutePath();
        prefs.put("database", p.toString());
        return p;
    }

    AduViewer(Connection db, Path webDir) {
        super("ADU DB Viewer");
        this.db = db;
        this.webDir = webDir;
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setSize(1400, 850);
        setLocationRelativeTo(null);

        tabs.addTab("Videos", videosTab());
        peopleFinder = new PeopleFinder(db, this::showVideo,
                hasTable("performer_categories") ? new CategoryFilters(true) : null);
        tabs.addTab("People", peopleFinder);
        CategoryFilters pf = hasTable("performer_categories") ? new CategoryFilters(true) : null;
        tabs.addTab("Performers", masterDetailTab(
                "SELECT p.slug, p.slug AS photo, p.name, "      // photo: round avatar, hidden by the NSFW filter
                        + (pf != null ? "p.gender, p.gender_basis AS gender_from, " : "")
                        + "p.site_video_count AS videos_on_site, p.directory_rank AS rank, "
                        + "p.total_views, (SELECT count(*) FROM video_performers vp WHERE vp.performer=p.slug) AS videos_here"
                        + (pf != null ? ", " + CategoryFilters.catsColumn() + " " : " ")
                        + "FROM performers p ORDER BY p.directory_rank IS NULL, p.directory_rank, p.name",
                "SELECT v.eid, v.title, v.duration_sec, v.views, v.rating_pct FROM videos v "
                        + "JOIN video_performers vp ON vp.eid=v.eid WHERE vp.performer=? ORDER BY v.views DESC",
                "slug", "Videos of this performer (from saved video pages, the directory and names in titles)",
                "performer", pf));
        tabs.addTab("Studios", masterDetailTab(
                "SELECT s.slug, s.name, count(v.eid) AS videos_here, sum(v.views) AS total_views "
                        + "FROM studios s LEFT JOIN videos v ON v.studio_slug=s.slug GROUP BY s.slug ORDER BY videos_here DESC",
                "SELECT v.eid, v.title, v.duration_sec, v.resolution, v.views, v.rating_pct FROM videos v "
                        + "WHERE v.studio_slug=? ORDER BY v.views DESC",
                "slug", "Videos from this studio"));
        masters.put("Studios", lastMaster);
        masterSearch.put("Studios", lastSearch);
        tabs.addTab("Tags", masterDetailTab(
                "SELECT t.slug, t.name, t.site_count AS videos_on_site, "
                        + "(SELECT count(*) FROM video_tags vt WHERE vt.tag=t.slug) AS tagged_here, "
                        + "(SELECT count(*) FROM appearances a WHERE a.page_kind='search' AND a.page_key=t.slug) AS in_search_page "
                        + "FROM tags t ORDER BY tagged_here + in_search_page DESC, t.site_count DESC",
                "SELECT v.eid, v.title, v.duration_sec, v.views, v.rating_pct, 'tag' AS source FROM videos v "
                        + "JOIN video_tags vt ON vt.eid=v.eid WHERE vt.tag=?1 "
                        + "UNION SELECT v.eid, v.title, v.duration_sec, v.views, v.rating_pct, 'search page' FROM videos v "
                        + "JOIN appearances a ON a.eid=v.eid WHERE a.page_kind='search' AND a.page_key=?1 "
                        + "ORDER BY 4 DESC",
                "slug", "Videos with this tag, or listed on its saved search page"));
        masters.put("Tags", lastMaster);
        masterSearch.put("Tags", lastSearch);
        tabs.addTab("Lists & searches", masterDetailTab(
                "SELECT page_kind || '|' || coalesce(page_key,'') AS id, page_kind AS kind, page_key AS page, "
                        + "count(*) AS videos FROM appearances GROUP BY page_kind, page_key ORDER BY kind, videos DESC",
                "SELECT v.eid, a.position, v.title, v.duration_sec, v.views, v.rating_pct FROM appearances a "
                        + "JOIN videos v ON v.eid=a.eid WHERE a.page_kind || '|' || coalesce(a.page_key,'') = ? "
                        + "ORDER BY a.position",
                "id", "Videos on this page, in the order they were listed"));
        JButton find = new JButton("Quick find  (Ctrl+K)");
        find.putClientProperty("JButton.buttonType", "borderless");
        find.setForeground(Theme.MUTED);
        find.addActionListener(e -> new QuickFind().setVisible(true));
        nsfw.setToolTipText("<html>While on, no thumbnails or photos are shown. Click to show images.<br>"
                + "<b>Esc</b>: turn it back on at once &nbsp; <b>Shift+Esc</b>: also minimise the window</html>");
        nsfw.addActionListener(e -> setImagesHidden(nsfw.isSelected()));
        // panic key: seen before any component can consume it, in this window or its dialogs;
        // the key still goes on to do its usual job (closing a popup or dialog)
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(e -> {
            if (e.getID() == java.awt.event.KeyEvent.KEY_PRESSED && e.getKeyCode() == java.awt.event.KeyEvent.VK_ESCAPE) {
                Window w = SwingUtilities.getWindowAncestor(e.getComponent());
                if (e.getComponent() == this || w == this || (w != null && w.getOwner() == this)) {
                    setImagesHidden(true);
                    if (e.isShiftDown()) setExtendedState(ICONIFIED);
                }
            }
            return false;
        });
        JPanel trailing = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        trailing.setOpaque(false);
        trailing.add(nsfw);
        trailing.add(find);
        tabs.putClientProperty("JTabbedPane.trailingComponent", trailing);
        getRootPane().registerKeyboardAction(e -> new QuickFind().setVisible(true),
                KeyStroke.getKeyStroke("ctrl K"), JComponent.WHEN_IN_FOCUSED_WINDOW);
        add(tabs);
        add(statusBar(), BorderLayout.SOUTH);
    }

    private void setImagesHidden(boolean hide) {
        hideImages = hide;
        nsfw.setSelected(hide);
        nsfw.setText(hide ? "NSFW filter: on" : "NSFW filter: off");
        if (hide) synchronized (LOAD_QUEUE) { LOAD_QUEUE.clear(); PENDING.clear(); }
        imageRefreshers.forEach(Runnable::run);
        for (Window w : Window.getWindows()) w.repaint();
    }

    private void selectTab(String title) {
        for (int i = 0; i < tabs.getTabCount(); i++) if (tabs.getTitleAt(i).equals(title)) tabs.setSelectedIndex(i);
    }

    /** Open a person in the People tab. */
    void showPerson(String slug) {
        selectTab("People");
        peopleFinder.focus(slug);
    }

    private void showInMaster(String tab, String key) {
        selectTab(tab);
        masterSearch.get(tab).setText("");
        masters.get(tab).selectKey(key);
    }

    // ------------------------------------------------------------ quick find
    /** Ctrl+K: type to search people, studios, tags and video titles; Enter jumps there. */
    private class QuickFind extends JDialog {
        record Hit(String kind, String key, String label, String extra) { }

        private final JTextField field = new JTextField();
        private final DefaultListModel<Hit> model = new DefaultListModel<>();
        private final JList<Hit> list = new JList<>(model);

        QuickFind() {
            super(AduViewer.this, "Quick find", true);
            setUndecorated(true);
            field.putClientProperty("JTextField.placeholderText", "Search people, studios, tags, videos…");
            field.setFont(field.getFont().deriveFont(17f));
            field.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));
            list.setCellRenderer(new DefaultListCellRenderer() {
                public Component getListCellRendererComponent(JList<?> l, Object v, int i, boolean sel, boolean foc) {
                    super.getListCellRendererComponent(l, v, i, sel, foc);
                    Hit h = (Hit) v;
                    String kindLbl = switch (h.kind) {
                        case "person" -> "Person";
                        case "studio" -> "Studio";
                        case "tag" -> "Tag";
                        default -> "Video";
                    };
                    setText("<html>" + esc(h.label) + "&nbsp;&nbsp;<font color='" + Theme.hex(Theme.MUTED) + "'>"
                            + kindLbl + (h.extra == null ? "" : " · " + esc(h.extra)) + "</font></html>");
                    setIcon(switch (h.kind) {
                        case "person" -> avatar(db, "performer", h.key, 36);
                        case "video" -> thumb(db, "video", h.key, 64);
                        default -> null;
                    });
                    setIconTextGap(12);
                    setBorder(BorderFactory.createEmptyBorder(4, 12, 4, 12));
                    return this;
                }
            });
            list.setFixedCellHeight(46);
            JScrollPane sp = new JScrollPane(list);
            sp.setPreferredSize(new Dimension(720, 460));
            JPanel p = new JPanel(new BorderLayout());
            p.setBorder(BorderFactory.createLineBorder(Theme.ACCENT, 1));
            p.add(field, BorderLayout.NORTH);
            p.add(sp);
            JLabel hint = new JLabel("  ↑↓ to move · Enter to open · Esc to close");
            hint.setForeground(Theme.MUTED);
            hint.setBorder(BorderFactory.createEmptyBorder(6, 4, 6, 4));
            p.add(hint, BorderLayout.SOUTH);
            setContentPane(p);
            pack();
            setLocationRelativeTo(AduViewer.this);

            onChange(field, this::search, 0);     // small query; Enter must see current results
            field.addKeyListener(new java.awt.event.KeyAdapter() {
                public void keyPressed(java.awt.event.KeyEvent e) {
                    int i = list.getSelectedIndex();
                    switch (e.getKeyCode()) {
                        case java.awt.event.KeyEvent.VK_DOWN -> list.setSelectedIndex(Math.min(i + 1, model.size() - 1));
                        case java.awt.event.KeyEvent.VK_UP -> list.setSelectedIndex(Math.max(i - 1, 0));
                        case java.awt.event.KeyEvent.VK_ENTER -> open(list.getSelectedValue());
                        case java.awt.event.KeyEvent.VK_ESCAPE -> dispose();
                        default -> { return; }
                    }
                    list.ensureIndexIsVisible(list.getSelectedIndex());
                }
            });
            list.addMouseListener(new MouseAdapter() {
                public void mouseClicked(MouseEvent e) {
                    if (e.getClickCount() == 2) open(list.getSelectedValue());
                }
            });
            getRootPane().registerKeyboardAction(e -> dispose(), KeyStroke.getKeyStroke("ESCAPE"),
                    JComponent.WHEN_IN_FOCUSED_WINDOW);
        }

        private void search() {
            model.clear();
            String q = field.getText().trim();
            if (q.length() < 2) return;
            String sql = "SELECT * FROM (SELECT 'person', slug, name, site_video_count || ' videos on site' FROM performers "
                    + "  WHERE name LIKE ?1 OR slug LIKE ?1 ORDER BY directory_rank IS NULL, directory_rank LIMIT 15) "
                    + "UNION ALL SELECT * FROM (SELECT 'studio', slug, name, NULL FROM studios WHERE name LIKE ?1 LIMIT 10) "
                    + "UNION ALL SELECT * FROM (SELECT 'tag', slug, name, site_count || ' on site' FROM tags "
                    + "  WHERE name LIKE ?1 ORDER BY site_count DESC LIMIT 8) "
                    + "UNION ALL SELECT * FROM (SELECT 'video', eid, title, NULL FROM videos WHERE title LIKE ?1 "
                    + "  ORDER BY views DESC LIMIT 20)";
            try (PreparedStatement ps = db.prepareStatement(sql)) {
                ps.setString(1, "%" + q + "%");
                ResultSet r = ps.executeQuery();
                while (r.next()) model.addElement(new Hit(r.getString(1), r.getString(2), r.getString(3), r.getString(4)));
            } catch (SQLException e) {
                model.addElement(new Hit("error", null, e.getMessage(), null));
            }
            if (!model.isEmpty()) list.setSelectedIndex(0);
        }

        private void open(Hit h) {
            if (h == null || h.key == null) return;
            dispose();
            switch (h.kind) {
                case "person" -> showPerson(h.key);
                case "studio" -> showInMaster("Studios", h.key);
                case "tag" -> showInMaster("Tags", h.key);
                default -> showVideo(h.key);
            }
        }
    }

    // ---------------------------------------------------------------- Videos tab
    private JComponent videosTab() {
        videoTable = new DataTable(db, "eid");
        videoTable.setPreferredWidth("title", 460);
        CategoryFilters cf = hasTable("video_categories") ? new CategoryFilters(false) : null;
        videoTable.hideColumns("performers", "tags", "cats");   // shown in the details pane; still searchable
        videoTable.load("SELECT o.eid, title, studio, duration_sec, resolution, views, rating_pct, "
                + "substr(upload_date,1,10) AS uploaded, performers, tags, times_listed"
                + (cf != null ? ", " + CategoryFilters.videoCatsColumn("o") : "")
                + " FROM video_overview o ORDER BY views DESC");

        JTextField search = new JTextField(28);
        JComboBox<String> res = new JComboBox<>(new String[]{"Any", "2160p", "1440p", "1080p", "720p", "480p", "360p"});
        JSpinner minMin = new JSpinner(new SpinnerNumberModel(0, 0, 600, 1));
        JCheckBox detailOnly = new JCheckBox("Only with full details");
        Runnable refilter = () -> {
            List<RowFilter<TableModel, Integer>> fs = new ArrayList<>();
            String q = search.getText().trim().toLowerCase();
            if (!q.isEmpty()) fs.add(videoTable.containsFilter(q, "title", "studio", "performers", "tags"));
            if (res.getSelectedIndex() > 0) fs.add(videoTable.equalsFilter("resolution", (String) res.getSelectedItem()));
            int m = (Integer) minMin.getValue();
            if (m > 0) fs.add(videoTable.minFilter("duration_sec", m * 60L));
            if (detailOnly.isSelected()) fs.add(videoTable.notNullFilter("uploaded"));
            if (cf != null) fs.addAll(cf.filters(videoTable));
            videoTable.setFilter(fs.isEmpty() ? null : RowFilter.andFilter(fs));
        };
        onChange(search, refilter);
        res.addActionListener(e -> refilter.run());
        minMin.addChangeListener(e -> refilter.run());
        detailOnly.addActionListener(e -> refilter.run());

        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT));
        bar.add(new JLabel("Search:"));
        bar.add(search);
        bar.add(new JLabel("  Resolution:"));
        bar.add(res);
        bar.add(new JLabel("  Min length (min):"));
        bar.add(minMin);
        bar.add(detailOnly);
        if (cf != null) {
            cf.components().forEach(bar::add);
            cf.onChange(refilter);
        }
        bar.add(videoTable.countLabel());

        VideoDetail detail = new VideoDetail();
        videoTable.onSelect(detail::show);

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, new JScrollPane(videoTable.table), detail);
        split.setResizeWeight(0.72);
        JPanel p = new JPanel(new BorderLayout());
        p.add(bar, BorderLayout.NORTH);
        p.add(split);
        return p;
    }

    /** Switch to the Videos tab and select the given video. */
    private void showVideo(String eid) {
        tabs.setSelectedIndex(0);
        if (!videoTable.selectKey(eid)) {
            JOptionPane.showMessageDialog(this, "That video is hidden by the current filter.");
        }
    }

    // ------------------------------------------------- generic list + videos tab
    private JComponent masterDetailTab(String masterSql, String detailSql, String keyCol, String detailTitle) {
        return masterDetailTab(masterSql, detailSql, keyCol, detailTitle, null);
    }

    /** @param thumbKind if set, show the stored thumbnail of that kind for the selected row */
    private JComponent masterDetailTab(String masterSql, String detailSql, String keyCol, String detailTitle,
                                       String thumbKind) {
        return masterDetailTab(masterSql, detailSql, keyCol, detailTitle, thumbKind, null);
    }

    private boolean hasTable(String name) {
        try (PreparedStatement ps = db.prepareStatement("SELECT 1 FROM sqlite_master WHERE name=?")) {
            ps.setString(1, name);
            return ps.executeQuery().next();
        } catch (SQLException e) {
            return false;
        }
    }

    /** Gender / orientation / content filters (Performers, People and Videos tabs), plus a right-click
     *  gender correction. Filters a table that has a hidden 'cats' column ("|anal|pov|") and,
     *  if withGender, a 'gender' column. */
    class CategoryFilters {
        final boolean withGender;
        /** When a performer counts as being in a category: 15% of their videos, or at least 3 of them. */
        static final String HAS_CATEGORY = "(pc.share >= 0.15 OR pc.videos >= 3)";
        final JComboBox<String> gender = new JComboBox<>(new String[]{"Any", "Female", "Male", "Trans", "Unknown"});
        final JComboBox<Object> orientation = new JComboBox<>();
        final JButton contentBtn = new JButton("Content: any ▾");
        final JPopupMenu contentMenu = new JPopupMenu();
        final List<JCheckBoxMenuItem> contentItems = new ArrayList<>();
        final JButton clear = new JButton("Clear");
        record Cat(String slug, String name) { public String toString() { return name; } }

        CategoryFilters(boolean withGender) {
            this.withGender = withGender;
            orientation.addItem("Any");
            try (Statement st = db.createStatement();
                 ResultSet r = st.executeQuery("SELECT slug, name, grp FROM categories ORDER BY grp DESC, rowid")) {
                while (r.next()) {
                    Cat c = new Cat(r.getString(1), r.getString(2));
                    if (r.getString(3).equals("Orientation")) orientation.addItem(c);
                    else {
                        JCheckBoxMenuItem it = new JCheckBoxMenuItem(c.name());
                        it.putClientProperty("CheckBoxMenuItem.doNotCloseOnMouseClick", true);
                        it.putClientProperty("cat", c);
                        contentItems.add(it);
                        contentMenu.add(it);
                    }
                }
            } catch (SQLException ignored) { }
            contentBtn.addActionListener(e -> contentMenu.show(contentBtn, 0, contentBtn.getHeight()));
            contentBtn.setToolTipText(withGender ? "Performers who have all the ticked kinds of videos"
                    : "Videos that are all the ticked kinds");
            gender.setToolTipText("Inferred: see the 'Gender from' column. Right-click a performer to correct it.");
        }

        /** The same controls in two short rows, for narrow side panels. */
        JComponent compactPanel() {
            JPanel r1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
            if (withGender) {
                r1.add(new JLabel("Gender:"));
                r1.add(gender);
            }
            r1.add(new JLabel(" Orientation:"));
            r1.add(orientation);
            JPanel r2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
            r2.add(contentBtn);
            r2.add(clear);
            JPanel p = new JPanel(new GridLayout(0, 1, 0, 4));
            p.add(r1);
            p.add(r2);
            return p;
        }

        /** SQL for the hidden 'cats' column filters() looks at; needs performers aliased as p. */
        static String catsColumn() {
            return "'|' || (SELECT group_concat(pc.category, '|') FROM performer_categories pc "
                    + "WHERE pc.performer=p.slug AND " + HAS_CATEGORY + ") || '|' AS cats";
        }

        List<JComponent> components() {
            return withGender
                    ? List.of(new JLabel("  Gender:"), gender, new JLabel("  Orientation:"), orientation,
                              new JLabel("  "), contentBtn, clear)
                    : List.of(new JLabel("  Orientation:"), orientation, new JLabel("  "), contentBtn, clear);
        }

        /** SQL for a video's hidden 'cats' column; needs the video's eid available as `alias`.eid. */
        static String videoCatsColumn(String alias) {
            return "'|' || (SELECT group_concat(vc.category, '|') FROM video_categories vc WHERE vc.eid="
                    + alias + ".eid) || '|' AS cats";
        }

        void onChange(Runnable r) {
            gender.addActionListener(e -> r.run());
            orientation.addActionListener(e -> r.run());
            for (JCheckBoxMenuItem it : contentItems) it.addActionListener(e -> {
                List<String> on = contentItems.stream().filter(AbstractButton::isSelected).map(AbstractButton::getText).toList();
                contentBtn.setText(on.isEmpty() ? "Content: any ▾"
                        : on.size() <= 2 ? "Content: " + String.join(", ", on) + " ▾" : "Content: " + on.size() + " picked ▾");
                r.run();
            });
            clear.addActionListener(e -> {
                gender.setSelectedIndex(0);
                orientation.setSelectedIndex(0);
                contentItems.forEach(it -> it.setSelected(false));
                contentBtn.setText("Content: any ▾");
                r.run();
            });
        }

        List<RowFilter<TableModel, Integer>> filters(DataTable t) {
            List<RowFilter<TableModel, Integer>> fs = new ArrayList<>();
            if (withGender && gender.getSelectedIndex() > 0) fs.add(t.equalsFilter("gender", (String) gender.getSelectedItem()));
            if (orientation.getSelectedItem() instanceof Cat c) fs.add(t.containsFilter("|" + c.slug() + "|", "cats"));
            for (JCheckBoxMenuItem it : contentItems)
                if (it.isSelected()) fs.add(t.containsFilter("|" + ((Cat) it.getClientProperty("cat")).slug() + "|", "cats"));
            return fs;
        }

        /** Right-click menu on the performer list: set their gender by hand (kept across rebuilds). */
        void installGenderMenu(DataTable t) {
            t.table.addMouseListener(new MouseAdapter() {
                public void mousePressed(MouseEvent e) { maybe(e); }
                public void mouseReleased(MouseEvent e) { maybe(e); }
                private void maybe(MouseEvent e) {
                    if (!e.isPopupTrigger()) return;
                    int row = t.table.rowAtPoint(e.getPoint());
                    if (row < 0) return;
                    t.table.setRowSelectionInterval(row, row);
                    String slug = t.selectedKey();
                    JPopupMenu m = new JPopupMenu();
                    for (String g : new String[]{"Female", "Male", "Trans"}) {
                        JMenuItem it = new JMenuItem("Set gender: " + g);
                        it.addActionListener(ev -> setGender(t, row, slug, g));
                        m.add(it);
                    }
                    m.addSeparator();
                    JMenuItem undo = new JMenuItem("Clear my setting (use the guess on next rebuild)");
                    undo.addActionListener(ev -> setGender(t, row, slug, null));
                    m.add(undo);
                    m.show(t.table, e.getX(), e.getY());
                }
            });
        }

        private void setGender(DataTable t, int viewRow, String slug, String g) {
            try {
                Connection w = writableDb();
                try (PreparedStatement ps = w.prepareStatement(g == null
                        ? "DELETE FROM performer_overrides WHERE slug=?"
                        : "INSERT INTO performer_overrides VALUES (?,?) ON CONFLICT(slug) DO UPDATE SET gender=excluded.gender")) {
                    ps.setString(1, slug);
                    if (g != null) ps.setString(2, g);
                    ps.executeUpdate();
                }
                if (g != null) try (PreparedStatement ps = w.prepareStatement(
                        "UPDATE performers SET gender=?, gender_basis='set by you' WHERE slug=?")) {
                    ps.setString(1, g);
                    ps.setString(2, slug);
                    ps.executeUpdate();
                }
                if (g != null) {
                    int mr = t.table.convertRowIndexToModel(viewRow);
                    t.model.setValueAt(g, mr, t.model.findColumn("gender"));
                    t.model.setValueAt("set by you", mr, t.model.findColumn("gender_from"));
                }
            } catch (SQLException ex) {
                JOptionPane.showMessageDialog(AduViewer.this, "Could not save: " + ex.getMessage()
                        + "\n(Is a script writing to the database right now?)");
            }
        }
    }

    private Connection writable;
    /** The viewer reads through a read-only connection; this one is only for your own corrections. */
    private Connection writableDb() throws SQLException {
        if (writable == null) {
            String url = db.getMetaData().getURL().replace("?mode=ro", "");
            writable = DriverManager.getConnection(url);
            try (Statement st = writable.createStatement()) {
                st.execute("PRAGMA busy_timeout=5000");
                st.execute("CREATE TABLE IF NOT EXISTS performer_overrides (slug TEXT PRIMARY KEY, gender TEXT)");
            }
        }
        return writable;
    }

    private JComponent masterDetailTab(String masterSql, String detailSql, String keyCol, String detailTitle,
                                       String thumbKind, CategoryFilters extra) {
        DataTable master = new DataTable(db, keyCol);
        if (extra != null) {
            master.hideColumns("cats");
            master.setPreferredWidth("gender", 80);
            master.setPreferredWidth("gender_from", 90);
            extra.installGenderMenu(master);
        }
        master.setPreferredWidth("name", 260);
        master.load(masterSql);
        lastMaster = master;
        DataTable videos = new DataTable(db, "eid");
        videos.setPreferredWidth("title", 460);
        JLabel photo = new JLabel("", SwingConstants.CENTER);
        photo.setForeground(Theme.MUTED);
        photo.setPreferredSize(new Dimension(300, 175));
        photo.setVisible(thumbKind != null);
        Consumer<String> showPhoto = key -> {
            if (thumbKind == null) return;
            ImageIcon ic = key == null ? null : storedThumb(thumbKind, key, 300);
            photo.setIcon(ic);
            photo.setText(key == null || ic != null ? "" : noImageText(thumbKind, key, 300, "No picture stored"));
        };
        master.onSelect(key -> {
            videos.load(detailSql, key);
            showPhoto.accept(key);
        });
        imageRefreshers.add(() -> showPhoto.accept(master.selectedKey()));
        videos.onDoubleClick(this::showVideo);

        JTextField search = new JTextField(24);
        lastSearch = search;
        Runnable refilter = () -> {
            List<RowFilter<TableModel, Integer>> fs = new ArrayList<>();
            String q = search.getText().trim().toLowerCase();
            if (!q.isEmpty()) fs.add(extra != null ? master.containsFilter(q, "name") : master.containsFilter(q));
            if (extra != null) fs.addAll(extra.filters(master));
            master.setFilter(fs.isEmpty() ? null : RowFilter.andFilter(fs));
        };
        onChange(search, refilter);
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT));
        bar.add(new JLabel("Filter:"));
        bar.add(search);
        if (extra != null) {
            extra.components().forEach(bar::add);
            extra.onChange(refilter);
        }
        bar.add(master.countLabel());

        JPanel right = new JPanel(new BorderLayout());
        JLabel hdr = new JLabel(detailTitle + " — double-click to open in Videos tab");
        hdr.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));
        hdr.setForeground(Theme.MUTED);
        JPanel north = new JPanel(new BorderLayout());
        north.add(photo, BorderLayout.NORTH);
        north.add(hdr, BorderLayout.SOUTH);
        right.add(north, BorderLayout.NORTH);
        right.add(new JScrollPane(videos.table));
        right.add(videos.countLabel(), BorderLayout.SOUTH);

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, new JScrollPane(master.table), right);
        split.setResizeWeight(0.45);
        JPanel p = new JPanel(new BorderLayout());
        p.add(bar, BorderLayout.NORTH);
        p.add(split);
        return p;
    }

    private ImageIcon storedThumb(String kind, String key, int width) {
        return thumb(db, kind, key, width);
    }

    private static final Map<String, ImageIcon> THUMB_CACHE = new LinkedHashMap<>(256, 0.75f, true) {
        protected boolean removeEldestEntry(Map.Entry<String, ImageIcon> e) { return size() > 1500; }
    };
    private static final ImageIcon NO_IMAGE = new ImageIcon();

    // Images are read and decoded on a background thread (own DB connection) so scrolling stays smooth.
    // thumb() returns at once: the image if it is cached, otherwise null while it loads; when a batch
    // has loaded, everything is repainted and the imageRefreshers run.
    private static final Deque<String[]> LOAD_QUEUE = new ArrayDeque<>();   // newest first: what's on screen now
    private static final Set<String> PENDING = new HashSet<>();
    private static Thread loader;
    private static final javax.swing.Timer REPAINT = new javax.swing.Timer(80, e -> {
        imageRefreshers.forEach(Runnable::run);
        for (Window w : Window.getWindows()) w.repaint();
    });
    static { REPAINT.setRepeats(false); }

    /** True while the image for this key is still being loaded (so "no picture" would be premature). */
    static boolean isLoading(String kind, String key, int width) {
        synchronized (LOAD_QUEUE) { return PENDING.contains(kind + "|" + key + "|" + width); }
    }

    /** Text for a label whose image is null: hidden, loading or really missing. */
    static String noImageText(String kind, String key, int width, String missing) {
        return hideImages ? HIDDEN_TEXT : isLoading(kind, key, width) ? "Loading…" : missing;
    }

    /** A thumbnail from the `thumbnails` table, scaled to the given width (cached);
     *  null if not stored, hidden by the NSFW filter, or still loading. */
    static ImageIcon thumb(Connection db, String kind, String key, int width) {
        if (key == null || hideImages) return null;
        String ck = kind + "|" + key + "|" + width;
        synchronized (LOAD_QUEUE) {
            ImageIcon cached = THUMB_CACHE.get(ck);
            if (cached != null) return cached == NO_IMAGE ? null : cached;
            if (PENDING.add(ck)) {
                LOAD_QUEUE.addFirst(new String[]{kind, key, String.valueOf(width), ck});
                if (LOAD_QUEUE.size() > 400) PENDING.remove(LOAD_QUEUE.removeLast()[3]);   // scrolled past long ago
                LOAD_QUEUE.notifyAll();
            }
            if (loader == null) startLoader(db);
        }
        return null;
    }

    private static void startLoader(Connection db) {
        loader = new Thread(() -> {
            Connection c;
            try {
                c = DriverManager.getConnection(db.getMetaData().getURL());
            } catch (SQLException e) {
                c = db;
            }
            while (true) {
                String[] job;
                synchronized (LOAD_QUEUE) {
                    while (LOAD_QUEUE.isEmpty()) {
                        try { LOAD_QUEUE.wait(); } catch (InterruptedException e) { return; }
                    }
                    job = LOAD_QUEUE.removeFirst();
                }
                ImageIcon ic = hideImages ? null : loadThumb(c, job[0], job[1], Integer.parseInt(job[2]));
                synchronized (LOAD_QUEUE) {
                    if (!hideImages) THUMB_CACHE.put(job[3], ic == null ? NO_IMAGE : ic);
                    PENDING.remove(job[3]);
                }
                SwingUtilities.invokeLater(REPAINT::restart);
            }
        }, "thumbnail-loader");
        loader.setDaemon(true);
        loader.start();
    }

    /** Same image cropped to a circle, for avatars. */
    static ImageIcon avatar(Connection db, String kind, String key, int size) {
        if (key == null || hideImages) return null;
        String ck = "avatar|" + kind + "|" + key + "|" + size;
        ImageIcon cached;
        synchronized (LOAD_QUEUE) { cached = THUMB_CACHE.get(ck); }
        if (cached != null) return cached == NO_IMAGE ? null : cached;
        int srcW = size * 16 / 9 + 1;
        ImageIcon src = thumb(db, kind, key, srcW);
        if (src == null && isLoading(kind, key, srcW)) return null;   // try again once it has loaded
        ImageIcon out = null;
        if (src != null) {
            BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = img.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setClip(new java.awt.geom.Ellipse2D.Float(0, 0, size, size));
            int w = src.getIconWidth(), h = src.getIconHeight();
            g.drawImage(src.getImage(), (size - w) / 2, (size - h) / 2, null);   // centre-crop
            g.dispose();
            out = new ImageIcon(img);
        }
        synchronized (LOAD_QUEUE) { THUMB_CACHE.put(ck, out == null ? NO_IMAGE : out); }
        return out;
    }

    private static ImageIcon loadThumb(Connection db, String kind, String key, int width) {
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT image FROM thumbnails WHERE kind=? AND key=? AND image IS NOT NULL")) {
            ps.setString(1, kind);
            ps.setString(2, key);
            ResultSet r = ps.executeQuery();
            if (!r.next()) return null;
            BufferedImage img = ImageIO.read(new java.io.ByteArrayInputStream(r.getBytes(1)));
            if (img == null) return null;
            int h = img.getHeight() * width / img.getWidth();
            BufferedImage out = new BufferedImage(width, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = out.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(img, 0, 0, width, h, null);
            g.dispose();
            return new ImageIcon(out);
        } catch (SQLException e) {
            return null;    // e.g. thumbnails table not created yet
        } catch (java.io.IOException e) {
            return null;
        }
    }

    private JComponent statusBar() {
        String txt;
        try (Statement s = db.createStatement()) {
            ResultSet r = s.executeQuery("SELECT (SELECT count(*) FROM videos), (SELECT count(*) FROM performers), "
                    + "(SELECT count(*) FROM studios), (SELECT count(*) FROM tags)");
            NumberFormat nf = NumberFormat.getIntegerInstance();
            txt = String.format("  %s videos · %s performers · %s studios · %s tags", nf.format(r.getLong(1)),
                    nf.format(r.getLong(2)), nf.format(r.getLong(3)), nf.format(r.getLong(4)));
        } catch (SQLException e) {
            txt = "  " + e.getMessage();
        }
        JLabel l = new JLabel(txt);
        l.setForeground(Theme.MUTED);
        l.setOpaque(true);
        l.setBackground(Theme.PANEL);
        l.setBorder(BorderFactory.createEmptyBorder(5, 6, 5, 6));
        return l;
    }

    // ----------------------------------------------------------- video details
    private class VideoDetail extends JPanel {
        private final JEditorPane info = new JEditorPane("text/html", "");
        private final JLabel thumb = new JLabel("", SwingConstants.CENTER);
        private final JButton openLocal = new JButton("Open saved page");
        private final JButton copyUrl = new JButton("Copy site URL");
        private String localFile, urlPath, eid;

        VideoDetail() {
            super(new BorderLayout(4, 4));
            imageRefreshers.add(() -> { if (eid != null) loadThumb(); });
            setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));
            info.setEditable(false);
            Theme.styleHtml(info);
            info.addHyperlinkListener(e -> {
                if (e.getEventType() == javax.swing.event.HyperlinkEvent.EventType.ACTIVATED
                        && e.getDescription().startsWith("person:"))
                    showPerson(e.getDescription().substring("person:".length()));
            });
            thumb.setPreferredSize(new Dimension(320, 180));   // thumbnails are stored at 320x180
            setPreferredSize(new Dimension(410, 600));
            thumb.setForeground(Theme.MUTED);
            JPanel top = new JPanel(new BorderLayout());
            top.add(thumb);
            JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT));
            buttons.add(openLocal);
            buttons.add(copyUrl);
            add(top, BorderLayout.NORTH);
            add(new JScrollPane(info));
            add(buttons, BorderLayout.SOUTH);
            openLocal.addActionListener(e -> openSavedPage());
            copyUrl.addActionListener(e -> Toolkit.getDefaultToolkit().getSystemClipboard()
                    .setContents(new StringSelection("https://www.xnxx.com" + urlPath), null));
            show(null);
        }

        void show(String eid) {
            localFile = urlPath = null;
            this.eid = eid;
            thumb.setIcon(null);
            thumb.setText("");
            if (eid == null) {
                info.setText("<html><body><p class='muted'><i>Select a video to see its details</i></p></body></html>");
                openLocal.setEnabled(false);
                copyUrl.setEnabled(false);
                return;
            }
            StringBuilder h = new StringBuilder("<html><body>");
            try (PreparedStatement ps = db.prepareStatement(
                    "SELECT v.*, s.name AS studio_name FROM videos v LEFT JOIN studios s ON s.slug=v.studio_slug WHERE eid=?")) {
                ps.setString(1, eid);
                ResultSet r = ps.executeQuery();
                if (!r.next()) return;
                localFile = r.getString("local_file");
                urlPath = r.getString("url_path");
                h.append("<h2>").append(esc(r.getString("title"))).append("</h2><table cellspacing='0' cellpadding='3'>");
                row(h, "Studio", r.getString("studio_name"));
                row(h, "Length", Fmt.duration(r.getObject("duration_sec")));
                row(h, "Resolution", r.getString("resolution"));
                row(h, "Views", Fmt.number(r.getObject("views")));
                Object rating = r.getObject("rating_pct");
                row(h, "Rating", rating == null ? null : Fmt.percent(rating));
                row(h, "Votes", r.getObject("votes_up") == null ? null
                        : "👍 " + Fmt.number(r.getObject("votes_up")) + "   👎 " + Fmt.number(r.getObject("votes_down")));
                row(h, "Comments", Fmt.number(r.getObject("comments")));
                String up = r.getString("upload_date");
                row(h, "Uploaded", up == null ? null : up.substring(0, Math.min(10, up.length())));
                row(h, "Video id", eid);
                h.append("</table>");
            } catch (SQLException e) {
                h.append(esc(e.getMessage()));
            }
            List<String> ppl = new ArrayList<>();
            try (PreparedStatement ps = db.prepareStatement("SELECT p.slug, p.name, vp.source FROM video_performers vp "
                    + "JOIN performers p ON p.slug=vp.performer WHERE vp.eid=? ORDER BY p.name")) {
                ps.setString(1, eid);
                ResultSet r = ps.executeQuery();
                while (r.next())
                    ppl.add("<a href='person:" + esc(r.getString(1)) + "'>" + esc(r.getString(2)) + "</a>"
                            + (r.getString(3).equals("title") ? " <span class='muted'>(from title)</span>" : ""));
            } catch (SQLException e) {
                ppl.add(esc(e.getMessage()));
            }
            if (!ppl.isEmpty())
                h.append("<p><span class='key'>Performers</span> <span class='muted'>— click to explore</span><br>")
                        .append(String.join(", ", ppl)).append("</p>");
            list(h, "Tags", "SELECT tag FROM video_tags WHERE eid=? ORDER BY tag", eid);
            list(h, "Listed on", "SELECT page_kind || coalesce(' / ' || page_key,'') || '  (#' || position || ')' "
                    + "FROM appearances WHERE eid=? ORDER BY page_kind, position", eid);
            info.setText(h.append("</body></html>").toString());
            info.setCaretPosition(0);
            openLocal.setEnabled(localFile != null);
            copyUrl.setEnabled(urlPath != null);
            loadThumb();
        }

        private void row(StringBuilder h, String k, String v) {
            if (v != null && !v.isEmpty())
                h.append("<tr><td class='key'>").append(k).append("</td><td>").append(esc(v)).append("</td></tr>");
        }

        private void list(StringBuilder h, String title, String sql, String eid) {
            List<String> items = new ArrayList<>();
            try (PreparedStatement ps = db.prepareStatement(sql)) {
                ps.setString(1, eid);
                ResultSet r = ps.executeQuery();
                while (r.next()) items.add(esc(r.getString(1)));
            } catch (SQLException e) {
                items.add(esc(e.getMessage()));
            }
            if (!items.isEmpty())
                h.append("<p><span class='key'>").append(title).append("</span><br>")
                        .append(String.join(", ", items)).append("</p>");
        }

        private void loadThumb() {
            ImageIcon ic = storedThumb("video", eid, 320);
            thumb.setIcon(ic);
            thumb.setText(ic != null ? "" : noImageText("video", eid, 320, "No thumbnail stored for this video"));
        }

        private void openSavedPage() {
            try {
                // saved pages have no .html extension; copy so the browser renders them
                Path src = webDir.resolve(localFile);
                Path tmp = Files.createTempFile("adu-", ".html");
                Files.copy(src, tmp, StandardCopyOption.REPLACE_EXISTING);
                tmp.toFile().deleteOnExit();
                Desktop.getDesktop().browse(tmp.toUri());
            } catch (Exception e) {
                JOptionPane.showMessageDialog(this, "Couldn't open page: " + e.getMessage());
            }
        }
    }

    // --------------------------------------------------------------- theme
    /** Dark theme. Text/background pairs are chosen for WCAG AAA (>= 7:1) contrast. */
    static final class Theme {
        static final Color BG = new Color(0x17181b);        // main background
        static final Color PANEL = new Color(0x1f2125);     // toolbars, headers, status bar
        static final Color ROW_ALT = new Color(0x1c1e22);   // zebra stripe
        static final Color TEXT = new Color(0xeceef2);      // primary text   (~16:1 on BG)
        static final Color MUTED = new Color(0xaeb5c0);     // secondary text (~9:1 on BG)
        static final Color ACCENT = new Color(0x6cb2ff);    // headings, focus (~8:1 on BG)
        static final Color SELECT = new Color(0x2b4c7e);    // selection (white text ~8:1)
        static final Color GRID = new Color(0x2a2d33);

        static String hex(Color c) {
            return String.format("#%06x", c.getRGB() & 0xffffff);
        }

        static void install() {
            FlatLaf.setGlobalExtraDefaults(Map.of(
                    "@background", hex(BG),
                    "@foreground", hex(TEXT),
                    "@accentColor", hex(ACCENT),
                    "@selectionBackground", hex(SELECT),
                    "@selectionForeground", "#ffffff",
                    "@selectionInactiveBackground", "#2c3440",
                    "@selectionInactiveForeground", hex(TEXT),
                    "@disabledForeground", "#8a919c"));
            FlatDarkLaf.setup();
            UIManager.put("defaultFont", UIManager.getFont("defaultFont").deriveFont(14f));
            UIManager.put("Table.alternateRowColor", ROW_ALT);
            UIManager.put("Table.background", BG);
            UIManager.put("Table.gridColor", GRID);
            UIManager.put("Table.showHorizontalLines", false);
            UIManager.put("Table.showVerticalLines", false);
            UIManager.put("Table.intercellSpacing", new Dimension(0, 0));
            UIManager.put("Table.cellMargins", new Insets(2, 8, 2, 8));
            UIManager.put("TableHeader.background", PANEL);
            UIManager.put("TableHeader.foreground", MUTED);
            UIManager.put("TableHeader.height", 30);
            UIManager.put("TableHeader.separatorColor", GRID);
            UIManager.put("TableHeader.bottomSeparatorColor", GRID);
            UIManager.put("TabbedPane.selectedForeground", TEXT);
            UIManager.put("TabbedPane.foreground", MUTED);
            UIManager.put("TabbedPane.underlineColor", ACCENT);
            UIManager.put("TabbedPane.tabHeight", 36);
            UIManager.put("TabbedPane.background", PANEL);
            UIManager.put("Panel.background", BG);
            UIManager.put("SplitPane.background", BG);
            UIManager.put("SplitPaneDivider.draggingColor", ACCENT);
            UIManager.put("ScrollPane.background", BG);
            UIManager.put("Viewport.background", BG);
            UIManager.put("Component.focusColor", ACCENT);
            UIManager.put("Component.arc", 8);
            UIManager.put("Button.arc", 8);
            UIManager.put("TextComponent.arc", 8);
            UIManager.put("ScrollBar.showButtons", false);
            UIManager.put("ScrollBar.width", 12);
            UIManager.put("ScrollBar.thumbArc", 999);
            UIManager.put("ScrollBar.thumbInsets", new Insets(2, 2, 2, 2));
            FlatLaf.updateUI();
        }

        /** The details pane is HTML, so it needs its own stylesheet. */
        static void styleHtml(JEditorPane p) {
            p.setBackground(BG);
            p.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 8));
            var kit = new javax.swing.text.html.HTMLEditorKit();
            var css = new javax.swing.text.html.StyleSheet();
            css.addStyleSheet(kit.getStyleSheet());
            Font f = UIManager.getFont("defaultFont");
            css.addRule("body { color: " + hex(TEXT) + "; background: " + hex(BG) + "; font-family: '"
                    + f.getFamily() + "'; font-size: " + f.getSize() + "pt; }");
            css.addRule("h2 { color: " + hex(ACCENT) + "; font-size: " + (f.getSize() + 3) + "pt; margin: 4px 0 8px 0; }");
            css.addRule("td { color: " + hex(TEXT) + "; padding: 2px 10px 2px 0; }");
            css.addRule(".key { color: " + hex(MUTED) + "; font-weight: bold; }");
            css.addRule(".muted { color: " + hex(MUTED) + "; }");
            css.addRule("p { margin-top: 10px; }");
            css.addRule("a { color: " + hex(ACCENT) + "; text-decoration: none; }");
            kit.setStyleSheet(css);
            p.setEditorKit(kit);
        }
    }

    // ------------------------------------------------------------- helpers
    static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** Run r when the text changes. While you type, it waits until you pause for 200 ms, so big
     *  tables are filtered once rather than on every keystroke; text set by the program applies at once. */
    static void onChange(JTextField f, Runnable r) {
        onChange(f, r, 200);
    }

    static void onChange(JTextField f, Runnable r, int delayMs) {
        javax.swing.Timer t = new javax.swing.Timer(delayMs, e -> r.run());
        t.setRepeats(false);
        Runnable changed = () -> {
            if (delayMs > 0 && f.isFocusOwner()) t.restart();
            else { t.stop(); r.run(); }
        };
        f.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { changed.run(); }
            public void removeUpdate(DocumentEvent e) { changed.run(); }
            public void changedUpdate(DocumentEvent e) { changed.run(); }
        });
        // Enter applies straight away
        f.addActionListener(e -> { if (t.isRunning()) { t.stop(); r.run(); } });
    }

    static final class Fmt {
        static final NumberFormat NF = NumberFormat.getIntegerInstance();

        static String number(Object o) {
            return o == null ? null : NF.format(((Number) o).longValue());
        }

        /** 484765386 -> "484.8M" */
        static String compact(Object o) {
            double v = ((Number) o).doubleValue();
            if (v >= 1e9) return String.format("%.1fB", v / 1e9);
            if (v >= 1e6) return String.format("%.1fM", v / 1e6);
            if (v >= 1e3) return String.format("%.1fK", v / 1e3);
            return String.valueOf((long) v);
        }

        static String percent(Object o) {
            return String.format("%.1f%%", ((Number) o).doubleValue());
        }

        static String duration(Object o) {
            if (o == null) return null;
            long s = ((Number) o).longValue();
            return s >= 3600 ? String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                    : String.format("%d:%02d", s / 60, s % 60);
        }
    }

    /** A JTable filled from a SQL query, with sorting, filtering and nice number formatting. */
    static final class DataTable {
        final JTable table = new JTable();
        private final Connection db;
        private final String keyCol;
        private DefaultTableModel model = new DefaultTableModel();
        private TableRowSorter<TableModel> sorter;
        private final JLabel count = new JLabel();
        private final Map<String, Integer> prefWidths = new HashMap<>();
        private final Set<String> hidden = new HashSet<>();

        void hideColumns(String... cols) {
            hidden.addAll(Arrays.asList(cols));
        }
        private static final Map<String, Integer> DEFAULT_WIDTHS = Map.ofEntries(
                Map.entry("title", 420), Map.entry("studio", 140), Map.entry("duration_sec", 80),
                Map.entry("resolution", 70), Map.entry("views", 85), Map.entry("total_views", 100),
                Map.entry("rating_pct", 75), Map.entry("uploaded", 112), Map.entry("times_listed", 65),
                Map.entry("position", 70), Map.entry("source", 100), Map.entry("rank", 70));
        private Consumer<String> selectListener, doubleClickListener;

        DataTable(Connection db, String keyCol) {
            this.db = db;
            this.keyCol = keyCol;
            table.setAutoResizeMode(JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS);
            table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
            table.setFillsViewportHeight(true);
            table.setRowHeight(28);
            count.setForeground(Theme.MUTED);
            table.getSelectionModel().addListSelectionListener(e -> {
                if (!e.getValueIsAdjusting() && selectListener != null) selectListener.accept(selectedKey());
            });
            table.addMouseListener(new MouseAdapter() {
                public void mouseClicked(MouseEvent e) {
                    if (e.getClickCount() == 2 && doubleClickListener != null && selectedKey() != null)
                        doubleClickListener.accept(selectedKey());
                }
            });
        }

        void load(String sql, Object... params) {
            Vector<String> cols = new Vector<>();
            Vector<Vector<Object>> rows = new Vector<>();
            try (PreparedStatement ps = db.prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
                ResultSet r = ps.executeQuery();
                ResultSetMetaData md = r.getMetaData();
                for (int i = 1; i <= md.getColumnCount(); i++) cols.add(md.getColumnLabel(i));
                while (r.next()) {
                    Vector<Object> row = new Vector<>();
                    for (int i = 1; i <= cols.size(); i++) {
                        Object o = r.getObject(i);
                        // normalise so each column sorts with one type
                        if (o instanceof Integer || o instanceof Long) o = ((Number) o).longValue();
                        else if (o instanceof Float || o instanceof Double) o = ((Number) o).doubleValue();
                        row.add(o);
                    }
                    rows.add(row);
                }
            } catch (SQLException e) {
                cols = new Vector<>(List.of("error"));
                rows = new Vector<>(List.of(new Vector<>(List.of(e.getMessage()))));
            }
            Class<?>[] types = new Class<?>[cols.size()];
            for (int c = 0; c < types.length; c++) {
                types[c] = Object.class;
                for (Vector<Object> row : rows)
                    if (row.get(c) != null) { types[c] = row.get(c).getClass(); break; }
            }
            // a numeric column may mix whole and decimal values: treat as Double
            for (int c = 0; c < types.length; c++) {
                if (types[c] == Long.class) {
                    boolean anyDouble = false;
                    for (Vector<Object> row : rows) if (row.get(c) instanceof Double) { anyDouble = true; break; }
                    if (anyDouble) {
                        types[c] = Double.class;
                        for (Vector<Object> row : rows)
                            if (row.get(c) instanceof Long l) row.set(c, l.doubleValue());
                    }
                }
            }
            model = new DefaultTableModel(rows, cols) {
                public boolean isCellEditable(int r, int c) { return false; }
                public Class<?> getColumnClass(int c) { return types[c]; }
            };
            table.setModel(model);
            boolean hasImages = cols.contains("thumb") || cols.contains("photo");
            table.setRowHeight(hasImages ? 58 : 28);
            sorter = new TableRowSorter<>(model);
            table.setRowSorter(sorter);
            sorter.addRowSorterListener(e -> updateCount());
            styleColumns();
            updateCount();
            if (selectListener != null) selectListener.accept(null);
        }

        private void styleColumns() {
            TableColumnModel cm = table.getColumnModel();
            for (int i = cm.getColumnCount() - 1; i >= 0; i--) {
                TableColumn tc = cm.getColumn(i);
                String name = model.getColumnName(tc.getModelIndex());
                if ((name.equals(keyCol) && cm.getColumnCount() > 1) || hidden.contains(name)) {
                    cm.removeColumn(tc);            // keep the key in the model, hide it from view
                    continue;
                }
                tc.setHeaderValue(pretty(name));
                Class<?> t = model.getColumnClass(tc.getModelIndex());
                if (name.equals("thumb") || name.equals("photo")) {
                    String kind = name.equals("thumb") ? "video" : "performer";
                    boolean round = kind.equals("performer");
                    int h = table.getRowHeight() - 6;
                    tc.setCellRenderer(new DefaultTableCellRenderer() {
                        protected void setValue(Object v) {
                            setText("");
                            setHorizontalAlignment(CENTER);
                            setIcon(v == null ? null : round ? avatar(db, kind, v.toString(), h)
                                    : thumb(db, kind, v.toString(), h * 16 / 9));
                        }
                    });
                    tc.setHeaderValue("");
                    int w = round ? h + 12 : h * 16 / 9 + 10;
                    tc.setMinWidth(w);
                    tc.setMaxWidth(w);
                    tc.setPreferredWidth(w);
                    continue;
                }
                if (name.startsWith("duration")) tc.setCellRenderer(renderer(Fmt::duration));
                else if (name.contains("views")) tc.setCellRenderer(renderer(Fmt::compact));
                else if (name.contains("rating") || name.endsWith("_pct")) tc.setCellRenderer(renderer(Fmt::percent));
                else if (t == Long.class || t == Double.class) tc.setCellRenderer(renderer(Fmt::number));
                Integer w = prefWidths.getOrDefault(name, DEFAULT_WIDTHS.get(name));
                if (w != null) tc.setPreferredWidth(w);
                else if (t != String.class) tc.setPreferredWidth(95);
                else tc.setPreferredWidth(140);
                if (t != String.class || DEFAULT_WIDTHS.containsKey(name)) tc.setMinWidth(Math.min(tc.getPreferredWidth(), 70));
            }
        }

        private static String pretty(String col) {
            if (col.equals("times_listed")) return "Listed";
            if (col.equals("resolution")) return "Res";
            String s = col.replace("_sec", "").replace("_pct", "").replace('_', ' ');
            return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
        }

        private static TableCellRenderer renderer(java.util.function.Function<Object, String> f) {
            DefaultTableCellRenderer r = new DefaultTableCellRenderer() {
                protected void setValue(Object v) { setText(v == null ? "" : f.apply(v)); }
            };
            r.setHorizontalAlignment(SwingConstants.RIGHT);
            return r;
        }

        void setPreferredWidth(String col, int w) {
            prefWidths.put(col, w);
        }

        JLabel countLabel() {
            return count;
        }

        private void updateCount() {
            count.setText("   " + Fmt.number((long) table.getRowCount()) + " of "
                    + Fmt.number((long) model.getRowCount()) + " rows");
        }

        void onSelect(Consumer<String> c) { selectListener = c; }

        void onDoubleClick(Consumer<String> c) { doubleClickListener = c; }

        String selectedKey() {
            int v = table.getSelectedRow();
            int k = model.findColumn(keyCol);
            if (v < 0 || k < 0) return null;
            Object o = model.getValueAt(table.convertRowIndexToModel(v), k);
            return o == null ? null : o.toString();
        }

        boolean selectKey(String key) {
            int k = model.findColumn(keyCol);
            for (int m = 0; m < model.getRowCount(); m++) {
                if (key.equals(String.valueOf(model.getValueAt(m, k)))) {
                    int v = table.convertRowIndexToView(m);
                    if (v < 0) return false;
                    table.setRowSelectionInterval(v, v);
                    table.scrollRectToVisible(table.getCellRect(v, 0, true));
                    return true;
                }
            }
            return false;
        }

        void setFilter(RowFilter<TableModel, Integer> f) {
            sorter.setRowFilter(f);
            updateCount();
        }

        /** Case-insensitive "contains" over the given columns (all columns if none given). */
        RowFilter<TableModel, Integer> containsFilter(String q, String... cols) {
            int[] idx = cols.length == 0 ? null : Arrays.stream(cols).mapToInt(model::findColumn).toArray();
            return new RowFilter<>() {
                public boolean include(Entry<? extends TableModel, ? extends Integer> e) {
                    int n = idx == null ? e.getValueCount() : idx.length;
                    for (int i = 0; i < n; i++) {
                        Object v = e.getValue(idx == null ? i : idx[i]);
                        if (v != null && v.toString().toLowerCase().contains(q)) return true;
                    }
                    return false;
                }
            };
        }

        RowFilter<TableModel, Integer> equalsFilter(String col, String value) {
            int c = model.findColumn(col);
            return new RowFilter<>() {
                public boolean include(Entry<? extends TableModel, ? extends Integer> e) {
                    return value.equals(e.getValue(c));
                }
            };
        }

        RowFilter<TableModel, Integer> minFilter(String col, long min) {
            int c = model.findColumn(col);
            return new RowFilter<>() {
                public boolean include(Entry<? extends TableModel, ? extends Integer> e) {
                    Object v = e.getValue(c);
                    return v instanceof Number n && n.longValue() >= min;
                }
            };
        }

        RowFilter<TableModel, Integer> notNullFilter(String col) {
            int c = model.findColumn(col);
            return new RowFilter<>() {
                public boolean include(Entry<? extends TableModel, ? extends Integer> e) {
                    return e.getValue(c) != null;
                }
            };
        }
    }
}
