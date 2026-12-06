import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Ellipse2D;
import java.sql.*;
import java.util.*;
import java.util.List;
import java.util.function.Consumer;

/**
 * "People" tab: build a group of performers and see what connects them.
 *
 * Left:  searchable list of performers (double-click or "Add" to put them in the group).
 * Top:   the group as removable chips, plus "appear together" (ALL) vs "any of them" (ANY),
 *        and whether to count links inferred from titles.
 * Right: everything about the group's videos: the videos, co-stars, studios, search pages
 *        and tags, plus a network graph of who appears with whom.
 */
class PeopleFinder extends JPanel {

    private final Connection db;
    private final Consumer<String> openVideo;
    private final LinkedHashMap<String, String> group = new LinkedHashMap<>();   // slug -> name

    private final JPanel chips = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
    private final JRadioButton modeAll = new JRadioButton("Appear together (all)", true);
    private final JRadioButton modeAny = new JRadioButton("Any of them");
    private final JCheckBox useTitles = new JCheckBox("Include names found in titles", true);
    private final JLabel summary = new JLabel();

    private final AduViewer.DataTable people;
    private final AduViewer.DataTable videos;
    private final AduViewer.DataTable costars;
    private final AduViewer.DataTable studios;
    private final AduViewer.DataTable searches;
    private final AduViewer.DataTable tags;
    private final Graph graph = new Graph();
    private final JTabbedPane results = new JTabbedPane();

    /** @param filters gender / orientation / content filters for the people list; null on an old database */
    PeopleFinder(Connection db, Consumer<String> openVideo, AduViewer.CategoryFilters filters) {
        super(new BorderLayout());
        this.db = db;
        this.openVideo = openVideo;

        // ---- left: all people ------------------------------------------------------------
        people = new AduViewer.DataTable(db, "slug");
        people.setPreferredWidth("name", 190);
        people.setPreferredWidth("linked_videos", 115);
        if (filters != null) {
            people.hideColumns("cats", "gender_from");   // basis shown in the Performers tab
            people.setPreferredWidth("gender", 70);
            filters.installGenderMenu(people);
        }
        people.load("SELECT p.slug, p.slug AS photo, p.name, "
                + (filters != null ? "p.gender, p.gender_basis AS gender_from, " : "")
                + "(SELECT count(*) FROM video_performers vp WHERE vp.performer=p.slug) AS linked_videos, "
                + "p.site_video_count AS on_site"
                + (filters != null ? ", " + AduViewer.CategoryFilters.catsColumn() : "")
                + " FROM performers p ORDER BY linked_videos DESC, p.directory_rank IS NULL, p.directory_rank");
        people.onDoubleClick(this::add);

        JTextField search = new JTextField(16);
        search.putClientProperty("JTextField.placeholderText", "Find a person…");
        JCheckBox linkedOnly = new JCheckBox("Only people with videos here", true);
        Runnable refilter = () -> {
            List<RowFilter<javax.swing.table.TableModel, Integer>> fs = new ArrayList<>();
            String q = search.getText().trim().toLowerCase();
            if (!q.isEmpty()) fs.add(people.containsFilter(q, "name", "slug"));
            if (linkedOnly.isSelected()) fs.add(people.minFilter("linked_videos", 1));
            if (filters != null) fs.addAll(filters.filters(people));
            people.setFilter(fs.isEmpty() ? null : RowFilter.andFilter(fs));
        };
        AduViewer.onChange(search, refilter);
        linkedOnly.addActionListener(e -> refilter.run());
        if (filters != null) filters.onChange(refilter);
        refilter.run();
        JButton addBtn = new JButton("Add to group ▸");
        addBtn.addActionListener(e -> add(people.selectedKey()));

        JPanel leftTop = new JPanel(new BorderLayout(4, 4));
        leftTop.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));
        leftTop.add(search, BorderLayout.NORTH);
        leftTop.add(linkedOnly, BorderLayout.CENTER);
        if (filters != null) leftTop.add(filters.compactPanel(), BorderLayout.SOUTH);
        JPanel leftBottom = new JPanel(new BorderLayout());
        leftBottom.setBorder(BorderFactory.createEmptyBorder(4, 6, 6, 6));
        leftBottom.add(people.countLabel(), BorderLayout.WEST);
        leftBottom.add(addBtn, BorderLayout.EAST);
        JPanel left = new JPanel(new BorderLayout());
        left.add(leftTop, BorderLayout.NORTH);
        left.add(new JScrollPane(people.table));
        left.add(leftBottom, BorderLayout.SOUTH);
        left.setPreferredSize(new Dimension(380, 600));

        // ---- top: the group --------------------------------------------------------------
        ButtonGroup bg = new ButtonGroup();
        bg.add(modeAll);
        bg.add(modeAny);
        modeAll.addActionListener(e -> refresh());
        modeAny.addActionListener(e -> refresh());
        useTitles.addActionListener(e -> refresh());
        useTitles.setToolTipText("Off = only performer links from the site's own data (video pages and directory)");
        JButton clear = new JButton("Clear");
        clear.addActionListener(e -> { group.clear(); refresh(); });
        JPanel opts = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        opts.add(modeAll);
        opts.add(modeAny);
        opts.add(new JLabel("   "));
        opts.add(useTitles);
        opts.add(clear);
        summary.setForeground(AduViewer.Theme.MUTED);
        opts.add(summary);
        JLabel groupLbl = new JLabel("Group:");
        groupLbl.setForeground(AduViewer.Theme.MUTED);
        JPanel groupRow = new JPanel(new BorderLayout());
        groupRow.add(groupLbl, BorderLayout.WEST);
        groupRow.add(chips);
        JPanel top = new JPanel(new BorderLayout());
        top.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, AduViewer.Theme.GRID),
                BorderFactory.createEmptyBorder(6, 8, 6, 8)));
        top.setBackground(AduViewer.Theme.PANEL);
        groupRow.setOpaque(false);
        chips.setOpaque(false);
        opts.setOpaque(false);
        top.add(groupRow, BorderLayout.NORTH);
        top.add(opts, BorderLayout.SOUTH);

        // ---- right: results about the group ---------------------------------------------
        videos = new AduViewer.DataTable(db, "eid");
        videos.setPreferredWidth("title", 380);
        videos.setPreferredWidth("people", 220);
        videos.onDoubleClick(openVideo);
        costars = new AduViewer.DataTable(db, "slug");
        costars.setPreferredWidth("name", 220);
        costars.onDoubleClick(this::add);
        studios = new AduViewer.DataTable(db, "slug");
        studios.setPreferredWidth("name", 260);
        searches = new AduViewer.DataTable(db, "page");
        tags = new AduViewer.DataTable(db, "slug");
        graph.onAdd = this::add;
        graph.onFocus = slug -> { group.clear(); add(slug); };

        results.addTab("Network", graph);
        results.addTab("Videos", tablePanel(videos, "Double-click a video to open it in the Videos tab"));
        results.addTab("Co-stars", tablePanel(costars, "People in these videos — double-click to add to the group"));
        results.addTab("Studios", tablePanel(studios, "Studios these videos come from"));
        results.addTab("Search pages", tablePanel(searches, "Saved search pages these videos were listed on"));
        results.addTab("Tags", tablePanel(tags, "Tags on these videos (only known for videos with a saved page)"));

        JPanel right = new JPanel(new BorderLayout());
        right.add(top, BorderLayout.NORTH);
        right.add(results);

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right);
        split.setResizeWeight(0.25);
        add(split);
        AduViewer.onImagesChanged(this::renderChips);   // avatars on the chips: NSFW switch, late loads
        refresh();
    }

    private JComponent tablePanel(AduViewer.DataTable t, String hint) {
        JPanel p = new JPanel(new BorderLayout());
        JLabel h = new JLabel(hint);
        h.setForeground(AduViewer.Theme.MUTED);
        h.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
        p.add(h, BorderLayout.NORTH);
        p.add(new JScrollPane(t.table));
        p.add(t.countLabel(), BorderLayout.SOUTH);
        return p;
    }

    /** Put one person in the group (from anywhere: list, co-stars, graph, quick find). */
    void add(String slug) {
        if (slug == null || group.containsKey(slug)) return;
        group.put(slug, nameOf(slug));
        refresh();
    }

    /** Replace the group with a single person. */
    void focus(String slug) {
        group.clear();
        add(slug);
    }

    private String nameOf(String slug) {
        try (PreparedStatement ps = db.prepareStatement("SELECT coalesce(name, slug) FROM performers WHERE slug=?")) {
            ps.setString(1, slug);
            ResultSet r = ps.executeQuery();
            return r.next() ? r.getString(1) : slug;
        } catch (SQLException e) {
            return slug;
        }
    }

    // ---------------------------------------------------------------- queries
    private static String lit(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    /** CTEs: `links` = performer links in use; `g` = the group's videos. */
    private String with() {
        String in = inList();
        String links = "links AS (SELECT * FROM video_performers"
                + (useTitles.isSelected() ? "" : " WHERE source <> 'title'") + ")";
        String g = modeAll.isSelected()
                ? "g AS (SELECT eid FROM links WHERE performer IN (" + in + ") GROUP BY eid "
                  + "HAVING count(DISTINCT performer)=" + group.size() + ")"
                : "g AS (SELECT DISTINCT eid FROM links WHERE performer IN (" + in + "))";
        return "WITH " + links + ", " + g + " ";
    }

    private String inList() {
        return group.isEmpty() ? "NULL" : String.join(",", group.keySet().stream().map(PeopleFinder::lit).toList());
    }

    private void refresh() {
        renderChips();
        refreshResults();
    }

    private void renderChips() {
        chips.removeAll();
        if (group.isEmpty()) {
            JLabel l = new JLabel("empty — add people from the list on the left");
            l.setForeground(AduViewer.Theme.MUTED);
            chips.add(l);
        }
        for (var e : group.entrySet()) {
            JButton chip = new JButton(e.getValue() + "  ✕",
                    AduViewer.avatar(db, "performer", e.getKey(), 22));
            chip.putClientProperty("JButton.buttonType", "roundRect");
            chip.setToolTipText("Remove from group");
            chip.addActionListener(ev -> { group.remove(e.getKey()); refresh(); });
            chips.add(chip);
        }
        chips.revalidate();
        chips.repaint();
    }

    private void refreshResults() {
        String w = with();
        String in = inList();
        videos.load(w + "SELECT v.eid, v.eid AS thumb, v.title, "
                + "(SELECT group_concat(p.name, ', ') FROM links l JOIN performers p ON p.slug=l.performer WHERE l.eid=v.eid) AS people, "
                + "s.name AS studio, v.duration_sec, v.views, "
                + "(SELECT group_concat(DISTINCT l.source) FROM links l WHERE l.eid=v.eid AND l.performer IN (" + in + ")) AS linked_via "
                + "FROM g JOIN videos v USING(eid) LEFT JOIN studios s ON s.slug=v.studio_slug ORDER BY v.views DESC");
        costars.load(w + "SELECT p.slug, p.slug AS photo, p.name, count(DISTINCT l.eid) AS shared_videos, "
                + "p.site_video_count AS on_site FROM links l JOIN g USING(eid) JOIN performers p ON p.slug=l.performer "
                + "WHERE l.performer NOT IN (" + in + ") GROUP BY p.slug ORDER BY shared_videos DESC, p.name");
        studios.load(w + "SELECT s.slug, s.name, count(*) AS videos, sum(v.views) AS total_views "
                + "FROM g JOIN videos v USING(eid) JOIN studios s ON s.slug=v.studio_slug "
                + "GROUP BY s.slug ORDER BY videos DESC, total_views DESC");
        searches.load(w + "SELECT a.page_key AS page, a.page_key AS search_term, count(DISTINCT a.eid) AS videos, "
                + "min(a.position) AS best_position FROM g JOIN appearances a USING(eid) "
                + "WHERE a.page_kind='search' GROUP BY a.page_key ORDER BY videos DESC, best_position");
        tags.load(w + "SELECT vt.tag AS slug, vt.tag, count(*) AS videos FROM g JOIN video_tags vt USING(eid) "
                + "GROUP BY vt.tag ORDER BY videos DESC, vt.tag");

        int n = videos.table.getModel().getRowCount();
        summary.setText(group.isEmpty() ? "" : "   " + n + " video" + (n == 1 ? "" : "s")
                + (modeAll.isSelected() && group.size() > 1 && n == 0 ? " — they never appear together; try “Any of them”" : ""));
        results.setTitleAt(1, "Videos (" + n + ")");
        results.setTitleAt(2, "Co-stars (" + costars.table.getModel().getRowCount() + ")");
        results.setTitleAt(3, "Studios (" + studios.table.getModel().getRowCount() + ")");
        results.setTitleAt(4, "Search pages (" + searches.table.getModel().getRowCount() + ")");
        results.setTitleAt(5, "Tags (" + tags.table.getModel().getRowCount() + ")");
        loadGraph(w, in);
    }

    /** Nodes = group + top co-stars in the group's videos; edges = videos shared between two of them. */
    private void loadGraph(String w, String in) {
        Map<String, Graph.Node> nodes = new LinkedHashMap<>();
        List<Graph.Edge> edges = new ArrayList<>();
        try (Statement st = db.createStatement()) {
            for (var e : group.entrySet()) nodes.put(e.getKey(), new Graph.Node(e.getKey(), e.getValue(), true, 0));
            ResultSet r = st.executeQuery(w + "SELECT p.slug, p.name, count(DISTINCT l.eid) n FROM links l "
                    + "JOIN g USING(eid) JOIN performers p ON p.slug=l.performer WHERE l.performer NOT IN (" + in + ") "
                    + "GROUP BY p.slug ORDER BY n DESC, p.name LIMIT " + Graph.MAX_OUTER);
            while (r.next()) nodes.put(r.getString(1), new Graph.Node(r.getString(1), r.getString(2), false, r.getInt(3)));
            if (!nodes.isEmpty()) {
                String ids = String.join(",", nodes.keySet().stream().map(PeopleFinder::lit).toList());
                r = st.executeQuery(w + "SELECT a.performer, b.performer, count(DISTINCT a.eid) FROM links a "
                        + "JOIN links b ON a.eid=b.eid AND a.performer < b.performer JOIN g ON g.eid=a.eid "
                        + "WHERE a.performer IN (" + ids + ") AND b.performer IN (" + ids + ") GROUP BY 1, 2");
                while (r.next()) edges.add(new Graph.Edge(r.getString(1), r.getString(2), r.getInt(3)));
            }
        } catch (SQLException ex) {
            graph.message = ex.getMessage();
        }
        graph.set(new ArrayList<>(nodes.values()), edges);
    }

    // ================================================================= network graph
    /** Group members in the middle, co-stars on a ring; line width = number of shared videos. */
    private class Graph extends JComponent {
        static final int MAX_OUTER = 24;

        record Node(String slug, String name, boolean member, int shared) { }

        record Edge(String a, String b, int weight) { }

        private List<Node> nodes = List.of();
        private List<Edge> edges = List.of();
        private final Map<String, Point> pos = new HashMap<>();
        private String hover;
        String message;
        Consumer<String> onAdd, onFocus;

        Graph() {
            setOpaque(true);
            setBackground(AduViewer.Theme.BG);
            ToolTipManager.sharedInstance().registerComponent(this);
            MouseAdapter m = new MouseAdapter() {
                public void mouseMoved(MouseEvent e) {
                    String h = nodeAt(e.getPoint());
                    if (!Objects.equals(h, hover)) {
                        hover = h;
                        setCursor(h == null ? Cursor.getDefaultCursor() : Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                        repaint();
                    }
                }

                public void mouseClicked(MouseEvent e) {
                    String s = nodeAt(e.getPoint());
                    if (s == null) return;
                    if (e.getClickCount() >= 2 || SwingUtilities.isRightMouseButton(e)) onFocus.accept(s);
                    else onAdd.accept(s);
                }
            };
            addMouseListener(m);
            addMouseMotionListener(m);
        }

        void set(List<Node> n, List<Edge> e) {
            nodes = n;
            edges = e;
            hover = null;
            repaint();
        }

        @Override
        public String getToolTipText(MouseEvent e) {
            String s = nodeAt(e.getPoint());
            if (s == null) return null;
            Node n = nodes.stream().filter(x -> x.slug.equals(s)).findFirst().orElse(null);
            if (n == null) return null;
            return "<html><b>" + AduViewer.esc(n.name) + "</b><br>"
                    + (n.member ? "In the group" : n.shared + " shared video" + (n.shared == 1 ? "" : "s"))
                    + "<br><i>Click: add to group · Double-click: focus on this person</i></html>";
        }

        private String nodeAt(Point p) {
            for (var e : pos.entrySet()) {
                Node n = nodes.stream().filter(x -> x.slug.equals(e.getKey())).findFirst().orElse(null);
                int r = n != null && n.member ? 34 : 26;
                if (e.getValue().distance(p) <= r) return e.getKey();
            }
            return null;
        }

        private void layoutNodes() {
            pos.clear();
            int w = getWidth(), h = getHeight();
            Point c = new Point(w / 2, h / 2);
            List<Node> inner = nodes.stream().filter(Node::member).toList();
            List<Node> outer = nodes.stream().filter(n -> !n.member).toList();
            double ri = inner.size() <= 1 ? 0 : Math.min(90, 40 + 14 * inner.size());
            for (int i = 0; i < inner.size(); i++) {
                double a = -Math.PI / 2 + 2 * Math.PI * i / Math.max(1, inner.size());
                pos.put(inner.get(i).slug, new Point(c.x + (int) (ri * Math.cos(a)), c.y + (int) (ri * Math.sin(a))));
            }
            double ro = Math.max(ri + 110, Math.min(w, h) / 2.0 - 60);
            for (int i = 0; i < outer.size(); i++) {
                double a = -Math.PI / 2 + 2 * Math.PI * i / outer.size();
                // stretch to an ellipse so wide windows are used well
                double rx = Math.max(ro, Math.min(w / 2.0 - 90, ro * 1.6));
                pos.put(outer.get(i).slug, new Point(c.x + (int) (rx * Math.cos(a)), c.y + (int) (ro * Math.sin(a))));
            }
        }

        @Override
        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(getBackground());
            g.fillRect(0, 0, getWidth(), getHeight());
            g.setFont(getFont());
            if (nodes.isEmpty()) {
                centered(g, message != null ? message : group.isEmpty()
                        ? "Add a person to the group to see who they appear with"
                        : "No connections found for this group", getHeight() / 2, AduViewer.Theme.MUTED);
                g.dispose();
                return;
            }
            layoutNodes();
            int maxW = edges.stream().mapToInt(Edge::weight).max().orElse(1);
            // edges: highlight those touching the hovered node
            for (Edge e : edges) {
                Point a = pos.get(e.a), b = pos.get(e.b);
                if (a == null || b == null) continue;
                boolean hot = hover != null && (hover.equals(e.a) || hover.equals(e.b));
                float width = 1.2f + 5f * e.weight / maxW;
                g.setStroke(new BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g.setColor(hot ? AduViewer.Theme.ACCENT : hover != null ? new Color(0x2a2e36) : new Color(0x3b4250));
                g.drawLine(a.x, a.y, b.x, b.y);
                if (hot || e.weight > 1) {
                    String lbl = String.valueOf(e.weight);
                    int mx = (a.x + b.x) / 2, my = (a.y + b.y) / 2;
                    FontMetrics fm = g.getFontMetrics();
                    int tw = fm.stringWidth(lbl) + 8;
                    g.setColor(AduViewer.Theme.PANEL);
                    g.fillRoundRect(mx - tw / 2, my - 9, tw, 18, 9, 9);
                    g.setColor(hot ? AduViewer.Theme.TEXT : AduViewer.Theme.MUTED);
                    g.drawString(lbl, mx - fm.stringWidth(lbl) / 2, my + 5);
                }
            }
            // nodes
            for (Node n : nodes) {
                Point p = pos.get(n.slug);
                int r = n.member ? 32 : 24;
                boolean hot = n.slug.equals(hover);
                ImageIcon ic = AduViewer.avatar(db, "performer", n.slug, r * 2);
                if (ic != null) g.drawImage(ic.getImage(), p.x - r, p.y - r, null);
                else {
                    g.setColor(AduViewer.Theme.PANEL);
                    g.fill(new Ellipse2D.Float(p.x - r, p.y - r, 2 * r, 2 * r));
                    g.setColor(AduViewer.Theme.MUTED);
                    String ini = initials(n.name);
                    FontMetrics fm = g.getFontMetrics();
                    g.drawString(ini, p.x - fm.stringWidth(ini) / 2, p.y + fm.getAscent() / 2 - 2);
                }
                g.setStroke(new BasicStroke(n.member ? 3f : hot ? 2.5f : 1.5f));
                g.setColor(n.member ? AduViewer.Theme.ACCENT : hot ? AduViewer.Theme.TEXT : new Color(0x4a5160));
                g.draw(new Ellipse2D.Float(p.x - r, p.y - r, 2 * r, 2 * r));
                // label with a backing so it stays readable over edges
                String label = n.name + (n.member ? "" : "  ·  " + n.shared);
                FontMetrics fm = g.getFontMetrics();
                int tw = fm.stringWidth(label);
                int ty = p.y + r + 6;
                g.setColor(new Color(0x17, 0x18, 0x1b, 220));
                g.fillRoundRect(p.x - tw / 2 - 5, ty, tw + 10, fm.getHeight() + 2, 8, 8);
                g.setColor(n.member || hot ? AduViewer.Theme.TEXT : AduViewer.Theme.MUTED);
                g.drawString(label, p.x - tw / 2, ty + fm.getAscent() + 1);
            }
            int more = nodes.size() - (int) nodes.stream().filter(Node::member).count();
            g.setColor(AduViewer.Theme.MUTED);
            g.drawString("Click a person to add them to the group · double-click to focus on them"
                    + (more >= MAX_OUTER ? "   (showing top " + MAX_OUTER + " co-stars)" : ""), 12, getHeight() - 12);
            g.dispose();
        }

        private void centered(Graphics2D g, String s, int y, Color c) {
            g.setColor(c);
            g.drawString(s, (getWidth() - g.getFontMetrics().stringWidth(s)) / 2, y);
        }

        private String initials(String name) {
            StringBuilder b = new StringBuilder();
            for (String part : name.split("\\s+")) if (!part.isEmpty() && b.length() < 2) b.append(part.charAt(0));
            return b.toString().toUpperCase();
        }
    }
}
