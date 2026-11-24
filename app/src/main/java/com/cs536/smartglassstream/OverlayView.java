package com.cs536.smartglassstream;

import android.content.Context;
import android.graphics.*;
import android.util.AttributeSet;
import android.view.View;
import java.util.*;

public class OverlayView extends View {

    public static class Item {
        public RectF normBox;           // 0-1 normalized, relative to input image size
        public String label;
        public String category;         // empty if sub-parts used
        public List<String[]> subParts; // [name, category], null if none
    }

    private List<Item> items = new ArrayList<>();

    private final Paint ovalPaint  = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint catPaint   = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subPaint   = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgPaint    = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint lightBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    static final Map<String, Integer> CAT_COLOR = new HashMap<>();
    static {
        CAT_COLOR.put("RECYCLABLE",    0xFF1565C0);
        CAT_COLOR.put("COMPOSTABLE",   0xFF2E7D32);
        CAT_COLOR.put("GENERAL WASTE", 0xFFC62828);
        CAT_COLOR.put("E-WASTE",       0xFF6A1B9A);
        CAT_COLOR.put("HAZARDOUS",     0xFF880E4F);
        CAT_COLOR.put("SCANNING",      0xFF9E9E9E);
    }

    public OverlayView(Context c, AttributeSet a) { super(c, a); init(); }
    public OverlayView(Context c)                 { super(c);    init(); }

    private void init() {
        ovalPaint.setStyle(Paint.Style.STROKE);
        ovalPaint.setStrokeWidth(3f);

        titlePaint.setColor(Color.WHITE);
        titlePaint.setTextSize(17f);
        titlePaint.setFakeBoldText(true);
        titlePaint.setShadowLayer(3f, 1f, 1f, Color.BLACK);

        catPaint.setTextSize(15f);
        catPaint.setFakeBoldText(true);

        subPaint.setTextSize(13f);
        subPaint.setFakeBoldText(true);

        bgPaint.setStyle(Paint.Style.FILL);
        bgPaint.setColor(0xBB000000);

        lightBgPaint.setStyle(Paint.Style.FILL);
        lightBgPaint.setColor(0xF2FFFFFF);
    }

    public void setItems(List<Item> newItems) {
        this.items = new ArrayList<>(newItems);
        postInvalidate();
    }

    public void clear() {
        items.clear();
        postInvalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float W = getWidth(), H = getHeight();
        for (Item it : items) {
            // Scale normalized box to view pixels
            RectF box = new RectF(
                it.normBox.left   * W, it.normBox.top    * H,
                it.normBox.right  * W, it.normBox.bottom * H);

            String domCat = it.category.isEmpty() ? dominantCat(it.subParts) : it.category;
            int color = CAT_COLOR.getOrDefault(domCat, 0xFFE65100);

            // Draw oval around detected object
            ovalPaint.setColor(color);
            canvas.drawOval(box, ovalPaint);

            float cx = box.centerX();

            // Label above oval
            String title = toTitle(it.label);
            float tw = titlePaint.measureText(title);
            float pad = 4f, lh = titlePaint.getTextSize();
            float labelTop = Math.max(lh + pad * 2, box.top);
            canvas.drawRoundRect(cx - tw/2f - pad, labelTop - lh - pad,
                    cx + tw/2f + pad, labelTop, 6f, 6f, bgPaint);
            canvas.drawText(title, cx - tw/2f, labelTop - pad * 0.5f, titlePaint);

            // Inside oval: sub-parts or single category
            if (it.subParts != null && !it.subParts.isEmpty()) {
                float lhSub = subPaint.getTextSize() + 4f;
                float startY = box.centerY() - (it.subParts.size() * lhSub) / 2f + subPaint.getTextSize();
                for (int i = 0; i < it.subParts.size(); i++) {
                    String[] p = it.subParts.get(i);
                    int pc = CAT_COLOR.getOrDefault(p[1], 0xFFBBBBBB);
                    String txt = p[0] + ": " + shortCat(p[1]);
                    float ptw = subPaint.measureText(txt);
                    float py = startY + i * lhSub;
                    canvas.drawRoundRect(cx - ptw/2f - 4f, py - subPaint.getTextSize() - 2f,
                            cx + ptw/2f + 4f, py + 4f, 4f, 4f, lightBgPaint);
                    subPaint.setColor(pc);
                    canvas.drawText(txt, cx - ptw/2f, py, subPaint);
                }
            } else {
                String cat = shortCat(domCat);
                float ctw = catPaint.measureText(cat);
                float cty = box.centerY() + catPaint.getTextSize() * 0.4f;
                canvas.drawRoundRect(cx - ctw/2f - 5f, cty - catPaint.getTextSize() - 2f,
                        cx + ctw/2f + 5f, cty + 5f, 5f, 5f, lightBgPaint);
                catPaint.setColor(color);
                canvas.drawText(cat, cx - ctw/2f, cty, catPaint);
            }
        }
    }

    private String shortCat(String c) {
        return "GENERAL WASTE".equals(c) ? "GEN. WASTE" : c;
    }

    private String dominantCat(List<String[]> parts) {
        if (parts == null || parts.isEmpty()) return "GENERAL WASTE";
        String[] priority = {"HAZARDOUS", "E-WASTE", "GENERAL WASTE", "RECYCLABLE", "COMPOSTABLE"};
        Set<String> cats = new HashSet<>();
        for (String[] p : parts) cats.add(p[1]);
        for (String pr : priority) if (cats.contains(pr)) return pr;
        return "GENERAL WASTE";
    }

    private String toTitle(String s) {
        if (s == null || s.isEmpty()) return s;
        StringBuilder sb = new StringBuilder();
        for (String w : s.split(" ")) {
            if (!w.isEmpty()) sb.append(Character.toUpperCase(w.charAt(0)))
                    .append(w.length() > 1 ? w.substring(1).toLowerCase() : "").append(" ");
        }
        return sb.toString().trim();
    }
}
