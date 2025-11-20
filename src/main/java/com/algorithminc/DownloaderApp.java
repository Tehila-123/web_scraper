package com.algorithminc;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

public class DownloaderApp {

    private static final String DB_FILE = "downloads.db";
    private static final DateTimeFormatter dtf = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    public static void main(String[] args) throws Exception {

        // Always ask for website URL
        System.out.print("Enter website URL (e.g. https://example.com): ");
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        String urlStr = br.readLine();

        URL url;
        try {
            url = new URL(urlStr);
            if (!url.getProtocol().startsWith("http"))
                throw new MalformedURLException("HTTP/HTTPS required");
        } catch (Exception ex) {
            System.err.println("Invalid URL: " + ex.getMessage());
            return;
        }

        String host = url.getHost();
        if (host == null || host.isBlank()) {
            System.err.println("Couldn't extract host from URL.");
            return;
        }

        // Create folder for website
        Path rootDir = Paths.get(host);
        if (!Files.exists(rootDir)) Files.createDirectories(rootDir);

        DBHelper db = new DBHelper(DB_FILE);
        db.init();

        long websiteStart = System.currentTimeMillis();

        // 1. Download homepage
        String path = url.getPath();
        String homeFilename = getFileNameFromPath(path);
        Path homeFile = rootDir.resolve(homeFilename);

        System.out.println("Downloading homepage to: " + homeFile);

        DownloadResult drHome = downloadToFileWithProgress(url.toString(), homeFile);
        System.out.printf("Homepage downloaded: %s (%,d bytes in %d ms)%n",
                homeFile, drHome.bytes, drHome.timeMs);

        // 2. Parse links from homepage
        Document doc = Jsoup.parse(homeFile.toFile(), "UTF-8", url.toString());
        Elements links = doc.select("a[href]");

        Set<String> linkSet = new LinkedHashSet<>();
        for (Element el : links) {
            String href = el.attr("href").trim();
            if (href.isEmpty()) continue;

            try {
                URL resolved = new URL(url, href);
                if (resolved.getHost().equalsIgnoreCase(host)) {
                    URI uri = new URI(
                            resolved.getProtocol(),
                            resolved.getHost(),
                            resolved.getPath(),
                            resolved.getQuery(),
                            null
                    );
                    linkSet.add(uri.toString());
                }
            } catch (Exception ignored) {}
        }

        System.out.println("Extracted links (same host) count: " + linkSet.size());

        int idx = 1;
        for (String l : linkSet) {
            System.out.println(idx++ + ". " + l);
        }

        long totalBytes = drHome.bytes;
        List<LinkReport> linkReports = new ArrayList<>();

        for (String link : linkSet) {
            db.insertLink(link, host, 0, 0);

            URL linkUrl = new URL(link);
            Path local = rootDir.resolve("." + linkUrl.getPath());

            if (linkUrl.getPath().endsWith("/")) {
                local = local.resolve("index.html");
            } else if (local.getFileName() == null || local.getFileName().toString().isBlank()) {
                local = local.resolve("index.html");
            }

            Path parent = local.getParent();
            if (parent != null && !Files.exists(parent)) Files.createDirectories(parent);

            DownloadResult dr = null;
            try {
                dr = downloadToFileWithProgress(link, local);
            } catch (Exception ex) {
                System.err.println("Failed: " + link + " -> " + ex.getMessage());
                continue;
            }

            totalBytes += dr.bytes;
            linkReports.add(new LinkReport(link, dr.bytes, dr.timeMs));

            System.out.printf("Finished %s -> %,d bytes in %d ms%n",
                    link, dr.bytes, dr.timeMs);

            db.updateLinkStats(link, dr.timeMs, dr.bytes);
        }

        long websiteEnd = System.currentTimeMillis();
        long elapsed = websiteEnd - websiteStart;
        long totalKb = totalBytes / 1024;

        db.insertWebsite(host, websiteStart, websiteEnd, elapsed, totalKb);
        long websiteId = db.getWebsiteIdByName(host);
        db.assignLinksToWebsite(websiteId, host);

        System.out.println("\n---- Download completion report ----");
        System.out.println("Website: " + host);
        System.out.println("Started: " + dtf.format(Instant.ofEpochMilli(websiteStart)));
        System.out.println("Finished: " + dtf.format(Instant.ofEpochMilli(websiteEnd)));
        System.out.printf("Total elapsed(ms): %d, total downloaded (KB): %d%n", elapsed, totalKb);

        System.out.println("\nLinks:");
        for (LinkReport lr : linkReports) {
            System.out.printf("- %s : %d KB in %d ms%n",
                    lr.link, lr.bytes / 1024, lr.timeMs);
        }

        System.out.println("\nYou can now view your data in: downloads.db");

        db.close();
    }

    private static String getFileNameFromPath(String path) {
        if (path == null || path.isBlank() || path.equals("/")) return "index.html";
        if (path.endsWith("/")) return "index.html";

        String[] parts = path.split("/");
        String last = parts[parts.length - 1];

        if (last.isBlank()) return "index.html";
        if (!last.contains(".")) return last + ".html";
        return last;
    }

    private static DownloadResult downloadToFileWithProgress(String urlStr, Path outFile) throws IOException {
        URL url = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);

        conn.connect();
        int response = conn.getResponseCode();
        if (response >= 400) {
            throw new IOException("Server returned HTTP code: " + response);
        }

        long contentLength = conn.getContentLengthLong();
        InputStream in = conn.getInputStream();

        try (BufferedInputStream bin = new BufferedInputStream(in);
             BufferedOutputStream bout = new BufferedOutputStream(Files.newOutputStream(outFile))) {

            byte[] buffer = new byte[8192];
            int n;
            long read = 0;
            long start = System.currentTimeMillis();
            long lastPrint = start;

            while ((n = bin.read(buffer)) != -1) {
                bout.write(buffer, 0, n);
                read += n;

                long now = System.currentTimeMillis();
                if (now - lastPrint >= 500) {
                    if (contentLength > 0) {
                        double pct = read * 100.0 / contentLength;
                        System.out.printf("Downloading %s : %,d/%d bytes (%.1f%%)%n",
                                urlStr, read, contentLength, pct);
                    } else {
                        System.out.printf("Downloading %s : %,d bytes%n", urlStr, read);
                    }
                    lastPrint = now;
                }
            }

            long end = System.currentTimeMillis();
            return new DownloadResult(read, end - start);
        } finally {
            conn.disconnect();
        }
    }

    private static class DownloadResult {
        long bytes;
        long timeMs;
        DownloadResult(long b, long t) { bytes = b; timeMs = t; }
    }

    private static class LinkReport {
        String link;
        long bytes;
        long timeMs;
        LinkReport(String l, long b, long t) { link = l; bytes = b; timeMs = t; }
    }

    static class DBHelper {
        private final String url;
        private Connection conn;

        DBHelper(String dbFile) {
            this.url = "jdbc:sqlite:" + dbFile;
        }

        void init() throws SQLException {
            conn = DriverManager.getConnection(url);
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS website (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                        "website_name TEXT UNIQUE," +
                        "download_start_date_time INTEGER," +
                        "download_end_date_time INTEGER," +
                        "total_elapsed_time INTEGER," +
                        "total_downloaded_kilobytes INTEGER" +
                        ")");

                st.execute("CREATE TABLE IF NOT EXISTS link (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                        "link_name TEXT," +
                        "website_id INTEGER," +
                        "total_elapsed_time INTEGER," +
                        "total_downloaded_kilobytes INTEGER," +
                        "FOREIGN KEY(website_id) REFERENCES website(id)" +
                        ")");
            }
        }

        void insertWebsite(String name, long start, long end, long elapsed, long kb) throws SQLException {
            String sql = "INSERT OR IGNORE INTO website " +
                    "(website_name, download_start_date_time, download_end_date_time, total_elapsed_time, total_downloaded_kilobytes)" +
                    " VALUES (?,?,?,?,?)";

            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, name);
                ps.setLong(2, start);
                ps.setLong(3, end);
                ps.setLong(4, elapsed);
                ps.setLong(5, kb);
                ps.executeUpdate();
            }
        }

        long getWebsiteIdByName(String name) throws SQLException {
            String sql = "SELECT id FROM website WHERE website_name=?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, name);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong("id") : -1;
                }
            }
        }

        void insertLink(String linkName, String host, long elapsed, long bytes) throws SQLException {
            String sql = "INSERT OR IGNORE INTO link " +
                    "(link_name, website_id, total_elapsed_time, total_downloaded_kilobytes) VALUES (?,?,?,?)";

            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, linkName);
                ps.setObject(2, null);
                ps.setLong(3, elapsed);
                ps.setLong(4, bytes / 1024);
                ps.executeUpdate();
            }
        }

        void updateLinkStats(String linkName, long elapsed, long bytes) throws SQLException {
            String sql = "UPDATE link SET total_elapsed_time=?, total_downloaded_kilobytes=? WHERE link_name=?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, elapsed);
                ps.setLong(2, bytes / 1024);
                ps.setString(3, linkName);
                ps.executeUpdate();
            }
        }

        void assignLinksToWebsite(long websiteId, String host) throws SQLException {
            if (websiteId < 0) return;

            String sql = "UPDATE link SET website_id=? " +
                    "WHERE website_id IS NULL AND instr(link_name, ?) > 0";

            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, websiteId);
                ps.setString(2, host);
                ps.executeUpdate();
            }
        }

        void close() throws SQLException {
            if (conn != null && !conn.isClosed()) conn.close();
        }
    }
}
