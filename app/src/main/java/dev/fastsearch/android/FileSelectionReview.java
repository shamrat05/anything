package dev.fastsearch.android;

/** A scrollable, read-only view of the exact files that a confirmation covers. */
final class FileSelectionReview {
    static void attach(AppSheet sheet,java.util.List<dev.fastsearch.core.FileEntry> entries){
        int available=Math.round(sheet.getContext().getResources().getDisplayMetrics().heightPixels*.40f);
        int count=entries.size();
        sheet.reviewList(list(sheet,entries),Math.max(sheet.dp(60),Math.min(available,sheet.dp(78*Math.min(count,5)))));
    }

    static java.util.List<dev.fastsearch.core.FileEntry> entries(FileClipboard.Snapshot snapshot){
        java.util.ArrayList<dev.fastsearch.core.FileEntry> rows=new java.util.ArrayList<>();
        for(int i=0;i<snapshot.entries.length();i++){
            org.json.JSONObject item=snapshot.entries.optJSONObject(i);
            if(item!=null){
                String path=item.optString("path");
                if(!path.isEmpty())rows.add(new dev.fastsearch.core.FileEntry(path,item.optBoolean("directory"),-1,0));
            }
        }
        return rows;
    }

    static android.widget.ListView list(AppSheet sheet,java.util.List<dev.fastsearch.core.FileEntry> entries){
        android.content.Context context=sheet.getContext();
        android.widget.ListView list=new android.widget.ListView(context);
        GroupedSurface.list(list,sheet.theme);
        list.setSelector(android.R.color.transparent);
        list.setAdapter(new android.widget.BaseAdapter(){
            @Override public int getCount(){return entries.size();}
            @Override public Object getItem(int index){return entries.get(index);}
            @Override public long getItemId(int index){return index;}
            @Override public boolean isEnabled(int index){return false;}
            @Override public boolean areAllItemsEnabled(){return false;}
            @Override public android.view.View getView(int index,android.view.View recycled,android.view.ViewGroup parent){
                android.widget.LinearLayout row=(android.widget.LinearLayout)recycled;
                if(row==null){
                    row=new android.widget.LinearLayout(context);
                    row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                    row.setMinimumHeight(sheet.dp(62));
                    row.setPaddingRelative(sheet.dp(10),sheet.dp(8),sheet.dp(10),sheet.dp(8));
                    android.widget.ImageView icon=new android.widget.ImageView(context);
                    icon.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    row.addView(icon,new android.widget.LinearLayout.LayoutParams(sheet.dp(22),sheet.dp(22)));
                    android.widget.LinearLayout fields=new android.widget.LinearLayout(context);
                    fields.setOrientation(android.widget.LinearLayout.VERTICAL);
                    android.widget.LinearLayout.LayoutParams remaining=new android.widget.LinearLayout.LayoutParams(0,-2,1);
                    remaining.setMarginStart(sheet.dp(10));
                    fields.addView(sheet.text("",14,sheet.theme.ink));
                    fields.addView(sheet.text("",12,sheet.theme.muted));
                    row.addView(fields,remaining);
                }
                dev.fastsearch.core.FileEntry entry=entries.get(index);
                android.widget.ImageView icon=(android.widget.ImageView)row.getChildAt(0);
                icon.setImageDrawable(UiTheme.fileGlyph(context,entry));
                android.widget.LinearLayout fields=(android.widget.LinearLayout)row.getChildAt(1);
                ((android.widget.TextView)fields.getChildAt(0)).setText(entry.name);
                ((android.widget.TextView)fields.getChildAt(1)).setText(entry.parent);
                GroupedSurface.bind(row,sheet.theme,GroupedSurface.position(index,entries.size()),false);
                return row;
            }
        });
        return list;
    }

    private FileSelectionReview(){}
}
