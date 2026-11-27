
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Отчёт по авансам по договорам с подрядчиками.
 *
 * Запуск (JDK 17+):
 *   java ReportServer.java              -> HTTP на порту 8080, данные в data/
 *   java ReportServer.java 8080 data    -> свой порт и папка данных
 *   java ReportServer.java --date 2026-11-10 [data] -> отчёт в консоль (CSV) и выход
 *
 * Эндпоинты:
 *   /report?date=ГГГГ-ММ-ДД            JSON
 *   /report?date=ГГГГ-ММ-ДД&format=csv CSV (разделитель ";")
 *   /health                            проверка живости
 */
 class ReportServer {

    private static final BigDecimal ZERO = BigDecimal.ZERO;
    Path path = Paths.get("data", "contracts.csv");
    // ---------- модели ----------

    record Contract(String id, String contractor, BigDecimal amount, LocalDate signedAt) {}
    record Work(String id, String contractId, String title, BigDecimal price, String status,
                LocalDate completedAt, LocalDate cancelledAt) {}
    record Payment(String id, String contractId, String workId, String purpose, BigDecimal amount,
                   String status, LocalDate createdAt, LocalDate paidAt, LocalDate refundedAt) {}
    record Data(List<Contract> contracts, List<Work> works, List<Payment> payments) {}

    record WorkRow(String workId, String title, String status, BigDecimal price,
                   BigDecimal paid, BigDecimal remaining) {}
    record ContractRow(String contractId, String contractor, BigDecimal contractAmount,
                       BigDecimal worksTotal, BigDecimal paid, BigDecimal remaining,
                       BigDecimal queued, BigDecimal unallocatedAdvance, BigDecimal overpaid,
                       List<WorkRow> works) {}

    public static void main(String[] args) throws Exception {

        // CLI-режим: java ReportServer.java --date 2026-11-10 [папка_данных]
        if (args.length > 0 && args[0].equals("--date")) {
            if (args.length < 2) {
                System.err.println("Использование: java ReportServer.java --date ГГГГ-ММ-ДД [папка_данных]");
                System.exit(2);
                return;
            }
            LocalDate date;
            try {
                date = LocalDate.parse(args[1].trim());
            } catch (DateTimeParseException e) {
                System.err.println("Неверный формат даты: " + args[1]);
                System.exit(2);
                return;
            }
            String dir = args.length > 2 ? args[2] : "data";
            System.out.println(buildCsv(load(dir), date));
            return;
        }

        int port;
        try {
            port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        } catch (NumberFormatException e) {
            System.err.println("Первый аргумент — порт (число) или --date ГГГГ-ММ-ДД");
            System.exit(2);
            return;
        }
        String dir = args.length > 1 ? args[1] : "data";

        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/health", ex -> respond(ex, 200, "{\"status\":\"ok\"}", "application/json"));
        server.createContext("/report", ex -> {
            try {
                Map<String, String> q = query(ex.getRequestURI().getRawQuery());
                String dateStr = q.get("date");
                if (dateStr == null || dateStr.isBlank()) {
                    respond(ex, 400, "{\"error\":\"Укажите дату: /report?date=ГГГГ-ММ-ДД\"}", "application/json");
                    return;
                }
                LocalDate date;
                try {
                    date = LocalDate.parse(dateStr.trim());
                } catch (DateTimeParseException e) {
                    respond(ex, 400, "{\"error\":\"Неверный формат даты, нужен ГГГГ-ММ-ДД\"}", "application/json");
                    return;
                }
                Data data = load(dir); // данные перечитываются на каждый запрос
                boolean csv = "csv".equalsIgnoreCase(q.getOrDefault("format", "json"));
                respond(ex, 200, csv ? buildCsv(data, date) : buildJson(data, date),
                        csv ? "text/csv" : "application/json");
            } catch (IOException e) {
                respond(ex, 500, "{\"error\":\"Не удалось прочитать данные: " + jsonEscape(e.toString()) + "\"}", "application/json");
            } catch (Exception e) {
                respond(ex, 500, "{\"error\":\"" + jsonEscape(e.toString()) + "\"}", "application/json");
            }
        });
        server.start();
        System.out.println("Сервис запущен: http://localhost:" + port
                + "/report?date=ГГГГ-ММ-ДД&format=csv|json  (данные: " + dir + ")");
    }

    // ---------- загрузка CSV ----------

    static Data load(String dir) throws IOException {
        List<Contract> contracts = new ArrayList<>();
        for (String[] r : readCsv(Paths.get(dir, "contracts.csv"))) {
            contracts.add(new Contract(field(r, 0), field(r, 1), money(field(r, 2)), dateOpt(field(r, 3))));
        }
        List<Work> works = new ArrayList<>();
        for (String[] r : readCsv(Paths.get(dir, "works.csv"))) {
            works.add(new Work(field(r, 0), field(r, 1), field(r, 2), money(field(r, 3)), field(r, 4),
                    dateOpt(field(r, 5)), dateOpt(field(r, 6))));
        }
        List<Payment> payments = new ArrayList<>();
        for (String[] r : readCsv(Paths.get(dir, "payments.csv"))) {
            payments.add(new Payment(field(r, 0), field(r, 1), field(r, 2), field(r, 3), money(field(r, 4)),
                    field(r, 5), dateOpt(field(r, 6)), dateOpt(field(r, 7)), dateOpt(field(r, 8))));
        }
        return new Data(contracts, works, payments);
    }

    static List<String[]> readCsv(Path path) throws IOException {
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        List<String[]> rows = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (i == 0) line = line.replace("\uFEFF", ""); // убираем BOM
            if (line.isBlank()) continue;
            rows.add(parseLine(line));
        }
        if (!rows.isEmpty()) rows.remove(0); // строка заголовка
        return rows;
    }

    /** Разбор строки CSV с кавычками и удвоенными кавычками внутри. */
    static String[] parseLine(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') { cur.append('"'); i++; }
                    else inQuotes = false;
                } else {
                    cur.append(c);
                }
            } else if (c == '"') {
                inQuotes = true;
            } else if (c == ',') {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString());
        return out.toArray(new String[0]);
    }

    static String field(String[] r, int i) {
        return i < r.length && r[i] != null ? r[i].trim() : "";
    }

    static BigDecimal money(String s) {
        s = s == null ? "" : s.replace(" ", "").replace("\u00A0", "");
        if (s.isEmpty()) return ZERO;
        return new BigDecimal(s.replace(',', '.'));
    }

    static LocalDate dateOpt(String s) {
        s = s == null ? "" : s.trim();
        return s.isEmpty() ? null : LocalDate.parse(s);
    }

    // ---------- расчёт ----------

    static List<ContractRow> buildReport(Data data, LocalDate d) {
        Map<String, List<Work>> worksByContract = group(data.works(), Work::contractId);
        Map<String, List<Payment>> paysByContract = group(data.payments(), Payment::contractId);

        List<ContractRow> result = new ArrayList<>();
        for (Contract c : data.contracts()) {
            List<Work> works = worksByContract.getOrDefault(c.id(), new ArrayList<>());
            List<Payment> pays = paysByContract.getOrDefault(c.id(), new ArrayList<>());

            BigDecimal queued = ZERO;
            List<Payment> live = new ArrayList<>();
            for (Payment p : pays) {
                if ("queued".equals(p.status())) {
                    if (p.createdAt() != null && !p.createdAt().isAfter(d)) queued = queued.add(p.amount());
                } else if (isOutAt(p, d)) {
                    live.add(p);
                }
            }
            live.sort(Comparator.comparing((Payment p) -> p.paidAt() == null ? LocalDate.MIN : p.paidAt())
                    .thenComparing(Payment::id)); // FIFO по дате ухода денег

            Map<String, BigDecimal> direct = new LinkedHashMap<>();
            BigDecimal pool = ZERO;
            for (Payment p : live) {
                if (p.workId() == null || p.workId().isEmpty()) pool = pool.add(p.amount());
                else direct.merge(p.workId(), p.amount(), BigDecimal::add);
            }

            // работы, входящие в отчёт на эту дату (отменённые до даты — исключаются)
            List<Work> active = new ArrayList<>();
            for (Work w : works) {
                boolean cancelledByDate = "cancelled".equals(w.status())
                        && (w.cancelledAt() == null || !w.cancelledAt().isAfter(d));
                if (!cancelledByDate) active.add(w);
            }

            // пул авансов раздаём по работам в порядке договора,
            // добирая каждую до (цена - прямые платежи); остаток пула — нераспределённый аванс
            Map<String, BigDecimal> alloc = new LinkedHashMap<>();
            for (Work w : active) {
                if (pool.signum() == 0) break;
                BigDecimal need = w.price().subtract(direct.getOrDefault(w.id(), ZERO)).max(ZERO);
                BigDecimal give = pool.min(need);
                if (give.signum() > 0) {
                    alloc.put(w.id(), give);
                    pool = pool.subtract(give);
                }
            }
            BigDecimal unallocated = pool;

            List<WorkRow> rows = new ArrayList<>();
            BigDecimal worksTotal = ZERO, paidSum = ZERO, remainingSum = ZERO, overpaidSum = ZERO;
            for (Work w : active) {
                BigDecimal paid = direct.getOrDefault(w.id(), ZERO).add(alloc.getOrDefault(w.id(), ZERO));
                BigDecimal remaining = w.price().subtract(paid).max(ZERO);
                BigDecimal overpaid = paid.subtract(w.price()).max(ZERO);
                rows.add(new WorkRow(w.id(), w.title(), w.status(), w.price(), paid, remaining));
                worksTotal = worksTotal.add(w.price());
                paidSum = paidSum.add(paid);
                remainingSum = remainingSum.add(remaining);
                overpaidSum = overpaidSum.add(overpaid);
            }
            result.add(new ContractRow(c.id(), c.contractor(), c.amount(), worksTotal, paidSum,
                    remainingSum, queued, unallocated, overpaidSum, rows));
        }
        return result;
    }

    /** Считаются ли деньги «у подрядчика» на дату d. */
    static boolean isOutAt(Payment p, LocalDate d) {
        if ("paid".equals(p.status())) {
            return p.paidAt() != null && !p.paidAt().isAfter(d);
        }
        if ("refunded".equals(p.status())) {
            if (p.refundedAt() != null && !p.refundedAt().isAfter(d)) return false; // уже вернул
            return p.paidAt() != null && !p.paidAt().isAfter(d);
        }
        return false;
    }

    static <T> Map<String, List<T>> group(List<T> items, java.util.function.Function<T, String> key) {
        Map<String, List<T>> out = new LinkedHashMap<>();
        for (T item : items) out.computeIfAbsent(key.apply(item), k -> new ArrayList<>()).add(item);
        return out;
    }

    // ---------- вывод ----------

    static String buildJson(Data data, LocalDate d) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"report_date\":\"").append(d).append("\",\"contracts\":[");
        List<ContractRow> rows = buildReport(data, d);
        for (int i = 0; i < rows.size(); i++) {
            ContractRow c = rows.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"contract_id\":\"").append(jsonEscape(c.contractId()))
                    .append("\",\"contractor\":\"").append(jsonEscape(c.contractor()))
                    .append("\",\"contract_amount\":\"").append(m(c.contractAmount()))
                    .append("\",\"works_total\":\"").append(m(c.worksTotal()))
                    .append("\",\"paid\":\"").append(m(c.paid()))
                    .append("\",\"remaining\":\"").append(m(c.remaining()))
                    .append("\",\"queued\":\"").append(m(c.queued()))
                    .append("\",\"unallocated_advance\":\"").append(m(c.unallocatedAdvance()))
                    .append("\",\"overpaid\":\"").append(m(c.overpaid()))
                    .append("\",\"works\":[");
            List<WorkRow> ws = c.works();
            for (int j = 0; j < ws.size(); j++) {
                WorkRow w = ws.get(j);
                if (j > 0) sb.append(',');
                sb.append("{\"work_id\":\"").append(jsonEscape(w.workId()))
                        .append("\",\"title\":\"").append(jsonEscape(w.title()))
                        .append("\",\"status\":\"").append(jsonEscape(w.status()))
                        .append("\",\"price\":\"").append(m(w.price()))
                        .append("\",\"paid\":\"").append(m(w.paid()))
                        .append("\",\"remaining\":\"").append(m(w.remaining()))
                        .append("\"}");
            }
            sb.append("]}");
        }
        sb.append("]}");
        return sb.toString();
    }

    static String buildCsv(Data data, LocalDate d) {
        StringBuilder sb = new StringBuilder();
        sb.append("contract_id;contractor;work_id;title;status;price;paid;remaining;queued;unallocated_advance;overpaid\n");
        for (ContractRow c : buildReport(data, d)) {
            for (WorkRow w : c.works()) {
                sb.append(csvField(c.contractId())).append(';')
                        .append(csvField(c.contractor())).append(';')
                        .append(csvField(w.workId())).append(';')
                        .append(csvField(w.title())).append(';')
                        .append(csvField(w.status())).append(';')
                        .append(m(w.price())).append(';')
                        .append(m(w.paid())).append(';')
                        .append(m(w.remaining())).append(";;;\n");
            }
            sb.append(csvField(c.contractId())).append(';')
                    .append(csvField(c.contractor())).append(";;ИТОГО по договору;;")
                    .append(m(c.worksTotal())).append(';')
                    .append(m(c.paid())).append(';')
                    .append(m(c.remaining())).append(';')
                    .append(m(c.queued())).append(';')
                    .append(m(c.unallocatedAdvance())).append(';')
                    .append(m(c.overpaid())).append('\n');
        }
        return sb.toString();
    }

    static String csvField(String s) {
        if (s == null) return "";
        if (s.contains(";") || s.contains("\"") || s.contains("\n")) {
            return '"' + s.replace("\"", "\"\"") + '"';
        }
        return s;
    }

    static String m(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    static String jsonEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '"') sb.append('\\').append('"');
            else if (ch == '\\') sb.append('\\').append('\\');
            else if (ch == '\n') sb.append('\\').append('n');
            else if (ch == '\r') sb.append('\\').append('r');
            else if (ch == '\t') sb.append('\\').append('t');
            else if (ch < 0x20) {
                sb.append('\\').append('u');
                String hex = Integer.toHexString(ch);
                while (hex.length() < 4) hex = "0" + hex;
                sb.append(hex);
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    static Map<String, String> query(String raw) {
        Map<String, String> out = new HashMap<>();
        if (raw == null || raw.isBlank()) return out;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            String v = eq < 0 ? "" : pair.substring(eq + 1);
            out.put(URLDecoder.decode(k, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8));
        }
        return out;
    }

    static void respond(HttpExchange ex, int code, String body, String type) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
    }
}