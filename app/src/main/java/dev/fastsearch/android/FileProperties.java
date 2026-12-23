package dev.fastsearch.android;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.format.Formatter;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.text.DateFormat;
import java.util.Date;

import dev.fastsearch.core.FileEntry;

/** Shared information panel for results, dual-pane Files, and the viewer. */
final class FileProperties {
    private FileProperties() {}

    static AppSheet show(Activity host, FileEntry entry, String path) {
        return show(host,entry,path,entry.directory?FileIndex.get(host):null);
    }

    static AppSheet show(Activity host, FileEntry entry, String path, FileIndex fileIndex) {
        AppSheet sheet = new AppSheet(host, host.getString(R.string.file_properties_properties));
        UiTheme theme = sheet.theme;
        sheet.content.setPadding(0,0,0,sheet.dp(4));
        LinearLayout summary = new LinearLayout(host);
        summary.setGravity(Gravity.CENTER_VERTICAL);
        summary.setPaddingRelative(sheet.dp(12),sheet.dp(10),sheet.dp(12),sheet.dp(10));
        GradientDrawable plate = AppSheet.shape(theme.selected,sheet.dp(14));

        summary.setBackground(plate);
        ImageView icon = new ImageView(host);
        icon.setImageTintList(null);
        icon.setImageDrawable(theme.expressive?IconShape.of(host,theme,entry.directory?R.drawable.ic_folder:FileTypes.icon(FileTypes.category(entry),FileSubtypes.extension(entry)),44):UiTheme.fileGlyph(host,entry));
        icon.setImportantForAccessibility(ImageView.IMPORTANT_FOR_ACCESSIBILITY_NO);
        int mark=sheet.dp(theme.expressive?44:30);
        summary.addView(icon,new LinearLayout.LayoutParams(mark,mark));
        LinearLayout title = new LinearLayout(host);
        title.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titleSize = new LinearLayout.LayoutParams(0,-2,1f);
        titleSize.setMarginStart(sheet.dp(12));
        summary.addView(title,titleSize);
        TextView name = sheet.text(entry.name,16,theme.ink);
        name.setTypeface(host.getResources().getFont(R.font.inter_semibold));
        if (Build.VERSION.SDK_INT >= 28) name.setAccessibilityHeading(true);
        name.setTextIsSelectable(true);
        title.addView(name);
        title.addView(sheet.text(StorageMapView.typeLabel(host,entry),12,theme.muted));
        sheet.content.addView(summary,new LinearLayout.LayoutParams(-1,-2));

        String size = entry.directory ? host.getString(R.string.file_action_card_detail_calculating_size)
                : entry.size < 0 ? host.getString(R.string.file_properties_detail_unavailable) : MainActivity.size(entry.size);
        String modified = entry.modified > 0 ? DateFormat.getDateTimeInstance(
                DateFormat.MEDIUM, DateFormat.SHORT).format(new Date(entry.modified)) : host.getString(R.string.file_properties_detail_unavailable);
        LinearLayout stats = new LinearLayout(host);
        stats.setPadding(0,sheet.dp(10),0,sheet.dp(5));
        LinearLayout sizeField=field(sheet,host.getString(R.string.file_properties_size),size);
        TextView sizeValue=(TextView)sizeField.getChildAt(1);
        stats.setBaselineAligned(false);
        stats.addView(sizeField,new LinearLayout.LayoutParams(0,-1,1f));
        LinearLayout.LayoutParams modifiedSize = new LinearLayout.LayoutParams(0,-1,1.4f);
        modifiedSize.setMarginStart(sheet.dp(10));
        stats.addView(field(sheet,host.getString(R.string.file_properties_modified),modified),modifiedSize);
        sheet.content.addView(stats,new LinearLayout.LayoutParams(-1,-2));

        boolean canCopy = path != null && !path.isEmpty();
        LinearLayout location = field(sheet,host.getString(R.string.file_properties_location),canCopy ? path : host.getString(R.string.file_properties_unavailable));
        if (canCopy) {
            android.widget.Button copy = new Controls.Key(host);
            copy.setText(R.string.file_properties_copy_path);
            copy.setOnClickListener(v -> {
                ClipboardManager clipboard = host.getSystemService(ClipboardManager.class);
                if (clipboard == null) return;
                clipboard.setPrimaryClip(ClipData.newPlainText(host.getString(R.string.file_properties_ui_file_path),path));
                if (Build.VERSION.SDK_INT < 33) Toast.makeText(host,host.getString(R.string.file_properties_path_copied),Toast.LENGTH_SHORT).show();
            });
            // The path and its copy key share a line.
            android.view.View words=location.getChildAt(1);location.removeView(words);
            LinearLayout line=new LinearLayout(host);line.setGravity(Gravity.CENTER_VERTICAL);
            line.addView(words,new LinearLayout.LayoutParams(0,-2,1f));line.addView(copy,new LinearLayout.LayoutParams(-2,-2));
            location.addView(line,new LinearLayout.LayoutParams(-1,-2));
        }
        sheet.content.addView(location,new LinearLayout.LayoutParams(-1,-2));
        access(host,sheet,canCopy?path:null,fileIndex==null?FileIndex.get(host).isRootEnabled():fileIndex.isRootEnabled());
        LinearLayout association=field(sheet,host.getString(R.string.file_properties_associated_app),"");
        association.setVisibility(android.view.View.GONE);
        sheet.content.addView(association,new LinearLayout.LayoutParams(-1,-2));
        sheet.show();
        boolean root=fileIndex!=null&&fileIndex.isRootEnabled();
        if(AppOwnerBadges.candidate(entry,entry.path(),root)){
            AppFileOwners owners=new AppFileOwners(host,()->association.setVisibility(android.view.View.GONE));
            Runnable stop=owners.request(java.util.Collections.singletonList(entry),root,sheet.dp(24),found->{
                AppFileOwners.Badge badge=found.get(entry.path());
                if(badge==null||!sheet.isShowing()||host.isDestroyed())return;
                boolean folder=badge.source==AppFileOwners.Source.APP_FOLDER;
                TextView caption=(TextView)association.getChildAt(0), value=(TextView)association.getChildAt(1);
                caption.setText(folder?host.getString(R.string.file_properties_associated_app):host.getString(R.string.file_properties_media_contributor));
                value.setText(host.getString(R.string.ui_three_lines,badge.label,badge.packageName,
                        host.getString(folder?R.string.release_app_folder_association:R.string.release_media_association)));
                value.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
                association.setVisibility(android.view.View.VISIBLE);
            });
            summary.addOnAttachStateChangeListener(new android.view.View.OnAttachStateChangeListener(){
                @Override public void onViewAttachedToWindow(android.view.View ignored){}
                @Override public void onViewDetachedFromWindow(android.view.View view){
                    stop.run();owners.close();view.removeOnAttachStateChangeListener(this);
                }
            });
        }
        if(entry.directory&&fileIndex!=null){
            sizeValue.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
            Runnable stop=fileIndex.folderSizes().observe(path,true, measured->{
                if(sheet.isShowing()&&!host.isDestroyed())sizeValue.setText(measured.details(host));
            });
            sizeValue.addOnAttachStateChangeListener(new android.view.View.OnAttachStateChangeListener(){
                @Override public void onViewAttachedToWindow(android.view.View ignored){}
                @Override public void onViewDetachedFromWindow(android.view.View view){
                    stop.run();view.removeOnAttachStateChangeListener(this);
                }
            });
            sheet.setOnDismissListener(closed->stop.run());
        }
        return sheet;
    }

    /** Who can read, change and run it: a small table that says yes or no without knowing the letters. */
    private static void access(Activity host,AppSheet sheet,String path,boolean root){
        if(path==null||!path.startsWith("/"))return;
        UiTheme theme=sheet.theme;
        LinearLayout card=field(sheet,host.getString(R.string.access_title),host.getString(R.string.access_reading));
        LinearLayout.LayoutParams place=new LinearLayout.LayoutParams(-1,-2);place.topMargin=sheet.dp(4);
        sheet.content.addView(card,place);
        TextView line=(TextView)card.getChildAt(1);
        boolean folder=new java.io.File(path).isDirectory();
        Thread look=new Thread(()->{
            FileAccess found=FileAccess.read(path,root);
            host.runOnUiThread(()->{
                if(!sheet.isShowing()||host.isDestroyed())return;
                if(found==null){line.setText(R.string.access_hidden);return;}
                line.setText(host.getString(found.writes?R.string.access_app_writes:found.reads?R.string.access_app_reads:R.string.access_app_none));
                String[] who={host.getString(R.string.access_owner,found.owner),host.getString(R.string.access_group,found.group),host.getString(R.string.access_others)};
                int[] what={R.string.access_read,R.string.access_write,folder?R.string.access_enter:R.string.access_run};
                for(int person=-1;person<3;person++){
                    LinearLayout row=new LinearLayout(host);row.setGravity(Gravity.CENTER_VERTICAL);row.setMinimumHeight(sheet.dp(person<0?26:34));
                    TextView name=sheet.text(person<0?found.letters()+"  "+found.octal():who[person],person<0?12:14,person<0?theme.muted:theme.ink);
                    name.setSingleLine();name.setEllipsize(android.text.TextUtils.TruncateAt.END);name.setTextIsSelectable(person<0);
                    row.addView(name,new LinearLayout.LayoutParams(0,-2,1));
                    StringBuilder spoken=new StringBuilder(name.getText());
                    for(int right=0;right<3;right++){
                        LinearLayout.LayoutParams cell=new LinearLayout.LayoutParams(sheet.dp(50),person<0?-2:sheet.dp(24));
                        if(person<0){TextView title=sheet.text(host.getString(what[right]),11,theme.muted);title.setGravity(Gravity.CENTER);row.addView(title,cell);continue;}
                        boolean yes=found.may(person,right);
                        ImageView mark=new ImageView(host);mark.setImageResource(yes?R.drawable.ic_check:R.drawable.ic_close);
                        int tone=IconShape.solid(theme,yes?IconShape.GREEN:right==1?IconShape.BLUE:IconShape.BLUE);
                        mark.setImageTintList(ColorStateList.valueOf(yes?IconShape.onSolid(theme,IconShape.GREEN):theme.muted));
                        mark.setBackground(yes?AppSheet.shape(tone,sheet.dp(12)):null);mark.setAlpha(yes?1f:.5f);
                        mark.setPadding(sheet.dp(4),sheet.dp(4),sheet.dp(4),sheet.dp(4));
                        android.widget.FrameLayout hold=new android.widget.FrameLayout(host);
                        hold.addView(mark,new android.widget.FrameLayout.LayoutParams(sheet.dp(24),sheet.dp(24),Gravity.CENTER));row.addView(hold,cell);
                        spoken.append(", ").append(host.getString(what[right])).append(' ').append(host.getString(yes?R.string.access_yes:R.string.access_no));
                    }
                    if(person>=0)row.setContentDescription(spoken);
                    card.addView(row,new LinearLayout.LayoutParams(-1,-2));
                }
                if(!found.label.isEmpty()){
                    TextView label=sheet.text(found.label,11,theme.muted);label.setTextIsSelectable(true);label.setPadding(0,sheet.dp(4),0,0);card.addView(label);
                }
            });
        },"file-access");
        look.setDaemon(true);
        // The table needs an open sheet to land in.
        card.post(look::start);
    }

    private static LinearLayout field(AppSheet sheet,String label,String value) {
        LinearLayout field = new LinearLayout(sheet.getContext());
        field.setOrientation(LinearLayout.VERTICAL);
        field.setPaddingRelative(sheet.dp(12),sheet.dp(7),sheet.dp(12),sheet.dp(6));
        field.setBackground(AppSheet.shape(sheet.theme.surface,sheet.dp(20)));
        TextView caption = sheet.text(label,12,sheet.theme.muted);
        caption.setPadding(0,0,0,sheet.dp(3));
        field.addView(caption);
        TextView text = sheet.text(value,14,sheet.theme.ink);
        text.setTextIsSelectable(true);
        field.addView(text,new LinearLayout.LayoutParams(-1,-2));
        return field;
    }
}
