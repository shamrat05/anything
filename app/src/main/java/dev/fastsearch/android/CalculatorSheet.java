package dev.fastsearch.android;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.math.BigDecimal;
import java.math.MathContext;

/** Works out what is typed while it is typed. */
final class CalculatorSheet {
    static void show(Activity activity) {
        AppSheet sheet = new AppSheet(activity, activity.getString(R.string.handy_calculator));
        ToolScreenStyle ui = new ToolScreenStyle(activity, sheet.theme);
        TextView sum = ui.title("", 34), result = ui.text("", 22, sheet.theme.muted);
        for (TextView view : new TextView[]{sum, result}) { view.setGravity(Gravity.END); view.setSingleLine(); view.setEllipsize(android.text.TextUtils.TruncateAt.START); view.setTextDirection(android.view.View.TEXT_DIRECTION_LTR); }
        result.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        result.setContentDescription(activity.getString(R.string.handy_copy_result));
        result.setMinHeight(ui.dp(40));
        result.setOnClickListener(view -> {
            if (result.length() == 0) return;
            activity.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("", result.getText()));
            android.widget.Toast.makeText(activity, R.string.root_line_copied, android.widget.Toast.LENGTH_SHORT).show();
        });
        sheet.content.addView(sum, new LinearLayout.LayoutParams(-1, ui.dp(56)));
        sheet.content.addView(result, new LinearLayout.LayoutParams(-1, -2));
        String[][] keys = {{"C", "( )", "%", "\u00f7"}, {"7", "8", "9", "\u00d7"}, {"4", "5", "6", "\u2212"}, {"1", "2", "3", "+"}, {"0", ".", "\u232b", "="}};
        for (String[] line : keys) {
            LinearLayout row = ui.row();
            for (String key : line) {
                Button button = ui.button(key, key.equals("="), () -> {
                    String now = sum.getText().toString();
                    switch (key) {
                        case "C": now = ""; break;
                        case "\u232b": now = now.isEmpty() ? "" : now.substring(0, now.length() - 1); break;
                        case "=": if (result.length() > 0) now = result.getText().toString(); break;
                        case "( )":
                            long open = now.chars().filter(c -> c == '(').count() - now.chars().filter(c -> c == ')').count();
                            boolean number = !now.isEmpty() && (Character.isDigit(now.charAt(now.length() - 1)) || now.endsWith(")") || now.endsWith("%"));
                            now += open > 0 && number ? ")" : number ? "\u00d7(" : "(";
                            break;
                        default:
                            // A second sign replaces the first.
                            if ("+\u00d7\u00f7\u2212".contains(key) && !now.isEmpty() && "+\u00d7\u00f7\u2212".indexOf(now.charAt(now.length() - 1)) >= 0) now = now.substring(0, now.length() - 1);
                            now += key;
                    }
                    sum.setText(now);
                    result.setText(solve(now));
                });
                button.setTextSize(22);
                button.setMinHeight(ui.dp(60));
                if ("+\u00d7\u00f7\u2212%( )".contains(key)) button.setTextColor(IconShape.glyph(sheet.theme, IconShape.BLUE));
                if (key.equals("\u232b")) button.setContentDescription(activity.getString(R.string.handy_backspace));
                ui.weight(row, button);
            }
            ui.add(sheet.content, row, 8);
        }
        sheet.show();
    }
    /** Empty while the sum is not finished. */
    static String solve(String text) {
        try {
            Reader reader = new Reader(text);
            BigDecimal value = reader.sum();
            if (reader.at < text.length()) return "";
            BigDecimal shown = value.round(new MathContext(12)).stripTrailingZeros();
            return shown.precision() - shown.scale() > 15 || shown.scale() > 12 ? shown.toString() : shown.toPlainString();
        } catch (ArithmeticException | NumberFormatException | StringIndexOutOfBoundsException unfinished) { return ""; }
    }
    private static final class Reader {
        private final String text;
        int at;
        Reader(String text) { this.text = text; }
        private boolean next(char sign) { if (at < text.length() && text.charAt(at) == sign) { at++; return true; } return false; }
        BigDecimal sum() {
            BigDecimal value = product();
            while (true) {
                if (next('+')) { int from = at; BigDecimal more = product(); value = value.add(percent(from) ? value.multiply(more) : more); }
                else if (next('\u2212')) { int from = at; BigDecimal more = product(); value = value.subtract(percent(from) ? value.multiply(more) : more); }
                else return value;
            }
        }
        /** 200 + 10% is 220. */
        private boolean percent(int from) { return at > from && text.substring(from, at).matches("[0-9.]+%"); }
        private BigDecimal product() {
            BigDecimal value = part();
            while (true) {
                if (next('\u00d7')) value = value.multiply(part(), MathContext.DECIMAL64);
                else if (next('\u00f7')) value = value.divide(part(), MathContext.DECIMAL64);
                else return value;
            }
        }
        private BigDecimal part() {
            if (next('\u2212')) return part().negate();
            BigDecimal value;
            if (next('(')) { value = sum(); if (!next(')')) throw new NumberFormatException(); }
            else {
                int from = at;
                while (at < text.length() && (Character.isDigit(text.charAt(at)) || text.charAt(at) == '.')) at++;
                value = new BigDecimal(text.substring(from, at));
            }
            while (next('%')) value = value.movePointLeft(2);
            return value;
        }
    }
    private CalculatorSheet() {}
}
