package com.pab.ficc.ibp.modelgate.server.service.monitor;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** 读取模型端的 Prometheus/OpenMetrics 文本，只保留配置指定的指标和标签。 */
public final class ModelMetricParser {
    private static final Pattern LABEL = Pattern.compile("\\s*([a-zA-Z_][a-zA-Z0-9_]*)\\s*=\\s*\"((?:[^\"\\\\]|\\\\.)*)\"\\s*(?:,|$)");
    private static final int MAX_LINE = 4096;
    private static final int MAX_BUCKETS = 100;

    public Reading parse(String body, ModelMonitorSettings.MetricNames names, Map<String, String> selector) {
        String bucketName = names.firstToken() + "_bucket";
        Worker worker = new Worker();
        body.lines().forEach(line -> sample(line.strip(), names, bucketName, selector, worker));
        return new Reading(worker.waiting.result(), worker.running.result(), worker.quantile.result(),
                validBuckets(worker) ? Map.copyOf(worker.buckets) : Map.of());
    }

    private void sample(String line, ModelMonitorSettings.MetricNames names, String bucketName,
                        Map<String, String> selector, Worker worker) {
        if (line.isEmpty() || line.length() > MAX_LINE || line.charAt(0) == '#') return;
        int end = 0;
        while (end < line.length() && line.charAt(end) != '{' && !Character.isWhitespace(line.charAt(end))) end++;
        String name = line.substring(0, end);
        if (!name.equals(names.waiting()) && !name.equals(names.running()) && !name.equals(names.firstToken())
                && !name.equals(bucketName)) return;
        if (end == line.length()) return;
        Map<String, String> labels = Map.of();
        if (line.charAt(end) == '{') {
            int close = labelEnd(line, end + 1);
            if (close < 0) return;
            labels = parseLabels(line.substring(end + 1, close));
            if (labels == null) return;
            end = close + 1;
        }
        if (!labels.entrySet().containsAll(selector.entrySet())) return;
        String tail = line.substring(end).stripLeading();
        int valueEnd = 0;
        while (valueEnd < tail.length() && !Character.isWhitespace(tail.charAt(valueEnd))) valueEnd++;
        Double value = number(tail.substring(0, valueEnd));
        if (value == null || !Double.isFinite(value) || value < 0) return;
        if (name.equals(names.waiting())) worker.waiting.set(nonnegativeInt(value));
        if (name.equals(names.running())) worker.running.set(nonnegativeInt(value));
        if (name.equals(names.firstToken()) && "0.95".equals(labels.get("quantile"))
                && value <= Double.MAX_VALUE / 1000) worker.quantile.set(value * 1000);
        if (name.equals(bucketName)) bucket(labels, value, worker);
    }

    /** 同一端点选择器若命中多条序列，舍弃有歧义的指标，避免把不同统计范围揉在一起。 */
    private void bucket(Map<String, String> labels, double value, Worker worker) {
        Double bound = number(labels.get("le"));
        if (bound == null || Double.isNaN(bound) || bound < 0 || value >= Long.MAX_VALUE
                || value != Math.rint(value)) return;
        var identity = new HashMap<>(labels);
        identity.remove("le");
        if (worker.histogramLabels == null) worker.histogramLabels = identity;
        if (!worker.histogramLabels.equals(identity) || worker.buckets.size() >= MAX_BUCKETS
                || worker.buckets.putIfAbsent(bound, (long) value) != null) {
            worker.ambiguousHistogram = true;
        }
    }

    private static boolean validBuckets(Worker worker) {
        if (worker.ambiguousHistogram || worker.buckets.size() < 2
                || !worker.buckets.containsKey(Double.POSITIVE_INFINITY)) return false;
        long previous = 0;
        for (long count : worker.buckets.values()) {
            if (count < previous) return false;
            previous = count;
        }
        return true;
    }

    private static Double number(String text) {
        if (text == null) return null;
        if ("+Inf".equals(text) || "Inf".equals(text)) return Double.POSITIVE_INFINITY;
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Integer nonnegativeInt(double value) {
        return value > Integer.MAX_VALUE || value != Math.rint(value) ? null : (int) value;
    }

    private static int labelEnd(String line, int start) {
        boolean quoted = false;
        for (int index = start; index < line.length(); index++) {
            char value = line.charAt(index);
            if (value == '\\' && quoted) index++;
            else if (value == '"') quoted = !quoted;
            else if (value == '}' && !quoted) return index;
        }
        return -1;
    }

    private static Map<String, String> parseLabels(String text) {
        if (text.isBlank()) return Map.of();
        Map<String, String> labels = new HashMap<>();
        var matcher = LABEL.matcher(text);
        int offset = 0;
        while (offset < text.length()) {
            matcher.region(offset, text.length());
            if (!matcher.lookingAt()) return null;
            if (labels.putIfAbsent(matcher.group(1), unescape(matcher.group(2))) != null) return null;
            offset = matcher.end();
        }
        return labels;
    }

    private static String unescape(String value) {
        StringBuilder result = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char c = value.charAt(index);
            if (c == '\\' && index + 1 < value.length()) {
                c = value.charAt(++index);
                if (c == 'n') c = '\n';
            }
            result.append(c);
        }
        return result.toString();
    }

    public record Reading(Integer waiting, Integer running, Double firstTokenP95Ms, Map<Double, Long> buckets) {
        public boolean usable() {
            return waiting != null || running != null || firstTokenP95Ms != null || !buckets.isEmpty();
        }
    }

    private static final class Worker {
        private final Single<Integer> waiting = new Single<>();
        private final Single<Integer> running = new Single<>();
        private final Single<Double> quantile = new Single<>();
        private final Map<Double, Long> buckets = new TreeMap<>();
        private Map<String, String> histogramLabels;
        private boolean ambiguousHistogram;
    }

    private static final class Single<T> {
        private T value;
        private int observed;

        void set(T candidate) {
            observed++;
            value = candidate;
        }

        T result() {
            return observed == 1 ? value : null;
        }
    }
}
