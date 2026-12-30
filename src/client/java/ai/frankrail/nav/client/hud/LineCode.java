package ai.frankrail.nav.client.hud;

import ai.frankrail.nav.client.MtrStripMapModel.InterchangeBadge;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a line is called on a badge. Numbered lines become their number ("10号线|Line 10" is 10, "T4线" is T4); named
 * lines give a list of forms from full to short, cut only between words, and the badge takes the first that fits.
 */
public final class LineCode {

    public enum Mark { TEXT, RAIL, AIR, BUS }

    public record Chip(Mark mark, List<String> forms, int rgb) {}

    private static final String CODE = "([A-Za-z]?\\d{1,3}|[A-Za-z\\u0391-\\u03A9\\u03B1-\\u03C9])";
    private static final Pattern ZH_NUMBERED = Pattern.compile("^" + CODE + "号?[线線綫](快线|快綫|快線|快)?$");
    private static final Pattern EN_NUMBERED = Pattern.compile("^Line\\s+" + CODE + "(\\s+Express)?$");
    /** "T1往鼓浪屿", "B1 Highspeed Shuttle", "11-T1联合": the code in front is the name riders use. */
    private static final Pattern LEADING = Pattern.compile("^([A-Za-z]{0,2}\\d{1,3}(?:-[A-Za-z]?\\d{1,3})?)(?=[\\u4e00-\\u9fff\\s])");
    private static final Pattern ZH_TAIL = Pattern.compile("(专列|出入|联络|聯絡|观光|觀光|轮船|輪船|轮渡|电车|電車|捷运|铁路环|鐵路環|铁路|鐵路|联合)$");

    private LineCode() {}

    public static List<String> forms(String zh, String en, boolean zhFirst) {
        Matcher m = ZH_NUMBERED.matcher(zh);
        if (!m.matches()) {
            m = EN_NUMBERED.matcher(en);
        }
        if (m.matches()) {
            return List.of(m.group(1) + (m.group(2) == null ? "" : zhFirst ? "快" : "E"));
        }
        m = LEADING.matcher(zhFirst || en.isEmpty() ? zh : en);
        if (m.find() && m.group(1).matches(".*\\d.*") && !m.group(1).matches("\\d+")) {
            return List.of(m.group(1));
        }
        List<String> out = new ArrayList<>(4);
        if (zhFirst || en.isEmpty()) {
            String t = zh.length() > 2 && zh.matches(".*[^快][线線綫]$") ? zh.substring(0, zh.length() - 1) : zh;
            t = t.replaceFirst("[线線綫](?=.期$)", "").replaceFirst("[线線綫](?=..$)", "");
            out.add(t);
            for (Matcher z = ZH_TAIL.matcher(t); t.length() > 4 && z.find(); z = ZH_TAIL.matcher(t)) {
                t = t.substring(0, z.start());
                out.add(t);
            }
            return out;
        }
        String t = en.replaceAll("(?i)\\bline\\b", "").replaceAll("\\s+", " ").trim();
        out.add(t.isEmpty() ? en : t);
        for (int cut = t.lastIndexOf(' '); cut > 0; cut = t.lastIndexOf(' ')) {
            t = t.substring(0, cut).trim();
            out.add(t);
        }
        return out;
    }

    /** Railway, flight and bus groups each use one colour: they stand for a mode, not for whichever route came first. */
    public static Chip chip(InterchangeBadge b, boolean zhFirst) {
        if (b.railway()) {
            return new Chip(Mark.RAIL, List.of(), 0x4A5564);
        }
        if (b.airport()) {
            return new Chip(Mark.AIR, List.of(), 0x00757D);
        }
        if (b.bus()) {
            return new Chip(Mark.BUS, List.of(), 0x4C7F48);
        }
        return new Chip(Mark.TEXT, forms(b.labelZh(), b.labelEn(), zhFirst), b.colorRgb() & 0xFFFFFF);
    }
}
