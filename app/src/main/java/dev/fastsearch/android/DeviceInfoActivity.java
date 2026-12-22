package dev.fastsearch.android;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.graphics.Color;
import android.content.res.ColorStateList;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import dev.fastsearch.core.BatteryTrend;

import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Read-only public system snapshot. No history, logging, broadcast subscription or background worker. */
public final class DeviceInfoActivity extends Activity {
    static final int REQUEST=1747;
    static final int SHOW_STORAGE=Activity.RESULT_FIRST_USER+10;
    private final ExecutorService reader=Executors.newSingleThreadExecutor();
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Runnable liveTick=()->request(false);
    private boolean visible,closed,running,fullPending;
    private int epoch, trendEpoch;
    private UiTheme theme;
    private ToolSurface ui;
    private View chargingPanel;
    private TextView sampled, trendSummary;
    private LinearLayout trendPanel;
    private BatteryTrendView trendView;
    private final BatteryTrend trend = new BatteryTrend();
    private Switch live;
    private ToolScreenStyle page;
    private ProgressBar charge,memoryBar,storageBar;
    private final java.util.Map<String,TextView> facts=new java.util.LinkedHashMap<>();
    private TextView level,chargeState,source,current,average,voltage,temp,health,eta,memory,storage,memoryStatus,thermal,mode,dpi;

    @Override protected void onCreate(Bundle state){
        theme=UiTheme.apply(this);super.onCreate(state);theme.bars(this);ui=new ToolSurface(this,theme);
        LinearLayout root=column();root.setBackgroundColor(theme.surface);
        root.setOnApplyWindowInsetsListener((v,insets)->{
            v.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        page=new ToolScreenStyle(this,theme);
        TextView title=page.title(getString(R.string.device_info_device_info),20);ui.heading(title);
        page.header(root,page.back(this::finish),title).setBackground(null);
        ScrollView scroll=new ScrollView(this);LinearLayout body=column();
        scroll.setFillViewport(true);scroll.setVerticalScrollBarEnabled(false);
        page.inset(body,14,6);scroll.addView(body);
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));

        // Battery first: one number, one bar, one short line.
        LinearLayout battery=column();chargingPanel=battery;page.inset(battery,18,16);
        battery.setBackground(AppSheet.shape(IconShape.card(theme,IconShape.GREEN),dp(28)));
        page.add(body,battery,0);
        LinearLayout glance=page.row();
        ImageView mark=page.shape(IconShape.of(this,theme,R.drawable.ic_battery,56));
        glance.addView(mark,new LinearLayout.LayoutParams(dp(56),dp(56)));
        LinearLayout words=column();words.setPaddingRelative(dp(14),0,0,0);
        level=ui.text(getString(R.string.device_unknown),32,theme.ink,true);words.addView(level);
        chargeState=ui.text(getString(R.string.device_unknown),14,theme.muted,true);words.addView(chargeState);
        glance.addView(words,new LinearLayout.LayoutParams(0,-2,1));
        eta=ui.text("",14,theme.ink,true);eta.setGravity(Gravity.END);glance.addView(eta,new LinearLayout.LayoutParams(-2,-2));
        page.add(battery,glance,0);
        charge=WaveBar.create(this);charge.setMax(100);page.add(battery,charge,12);
        live=new Switch(this);
        live.setText(R.string.ui_live_battery_samples_every_2_s);live.setTextColor(theme.ink);live.setTextSize(14);
        live.setTypeface(getResources().getFont(R.font.inter_medium));live.setPaddingRelative(dp(6),dp(5),dp(6),dp(5));
        live.setSwitchPadding(dp(12));live.setSwitchMinWidth(dp(42));live.setMinHeight(dp(48));live.setSaveEnabled(false);
        int[][] checked={{android.R.attr.state_checked},{}};
        live.setTrackDrawable(switchTrack(checked,new int[]{theme.selectionLine(),theme.searchOutline()}));
        live.setThumbDrawable(switchThumb(checked,new int[]{Color.WHITE,theme.dark?theme.ink:theme.chrome}));
        battery.addView(live,new LinearLayout.LayoutParams(-1,-2));
        trendPanel=column();
        trendPanel.setVisibility(View.GONE);
        trendView=new BatteryTrendView(this,theme.accent,theme.muted);
        trendPanel.addView(trendView,new LinearLayout.LayoutParams(-1,dp(48)));
        trendSummary=text("",13,theme.muted);
        trendPanel.addView(trendSummary);
        battery.addView(trendPanel);
        live.setOnCheckedChangeListener((button,on)->{
            trendEpoch++;
            trend.clear();
            updateTrend();
            trendPanel.setVisibility(on?View.VISIBLE:View.GONE);
            if(on&&canLive())request(false);else schedule();
        });
        // Four things people come here for, each with its own bar where a share makes sense.
        LinearLayout first=page.row(),second=page.row();
        memoryBar=WaveBar.create(this);storageBar=WaveBar.create(this);
        memory=fact(first,R.drawable.ic_compact,R.string.device_memory,memoryBar,null);
        storage=fact(first,R.drawable.ic_widget_storage,R.string.device_storage,storageBar,()->{setResult(SHOW_STORAGE);finish();});
        temp=fact(second,R.drawable.ic_brightness,R.string.device_temperature,null,null);
        mode=fact(second,R.drawable.ic_device_info,R.string.device_info_display,null,null);
        page.add(body,first,10);page.add(body,second,8);

        LinearLayout power=section(body,R.drawable.ic_battery,getString(R.string.device_info_battery));
        source=row(power,getString(R.string.device_info_power_source));
        current=row(power,getString(R.string.device_current));
        average=row(power,getString(R.string.device_average));
        voltage=row(power,getString(R.string.device_voltage));
        health=row(power,getString(R.string.device_condition));

        LinearLayout device=section(body,R.drawable.ic_type_app,getString(R.string.device_phone));
        row(device,getString(R.string.device_info_manufacturer)).setText(known(Build.MANUFACTURER));
        row(device,getString(R.string.device_info_model)).setText(known(Build.MODEL));
        row(device,getString(R.string.device_info_android)).setText(getString(R.string.release_android_version,known(Build.VERSION.RELEASE),Build.VERSION.SDK_INT));
        row(device,getString(R.string.device_info_security_patch)).setText(known(Build.VERSION.SECURITY_PATCH));
        if(Build.VERSION.SDK_INT>=31){
            String company=known(Build.SOC_MANUFACTURER),chip=known(Build.SOC_MODEL);
            row(device,getString(R.string.device_info_processor)).setText(getString(R.string.device_unknown).equals(company)?chip:company+" · "+chip);
        }
        row(device,getString(R.string.device_threads)).setText(String.valueOf(Runtime.getRuntime().availableProcessors()));
        String[] abis=Build.SUPPORTED_ABIS;
        row(device,getString(R.string.device_info_supported_abis)).setText(abis==null||abis.length==0?getString(R.string.device_unknown):String.join(", ",abis));
        dpi=row(device,getString(R.string.device_density));
        memoryStatus=row(device,getString(R.string.device_info_memory_pressure));
        thermal=row(device,getString(R.string.device_heat));

        LinearLayout notes=column();notes.setVisibility(View.GONE);
        int[] about={R.string.device_info_ui_positive_current_enters_the_battery_negative_means_the,R.string.device_info_ui_the_estimate_comes_from_android_and_changes_with,
                R.string.device_info_ui_active_resolution_and_nominal_refresh_rate_can_differ,R.string.device_info_ui_available_ram_includes_reclaimable_memory_storage_reflects_android,
                R.string.device_info_ui_android_reports_throttling_severity_not_a_measured_cpu};
        for(int note:about)explain(notes,getString(note));
        page.inset(notes,18,0);
        page.add(body,page.row(R.drawable.ic_help_center,getString(R.string.device_notes),null,()->{
            notes.setVisibility(notes.isShown()?View.GONE:View.VISIBLE);
            if(notes.getVisibility()==View.VISIBLE)scroll.post(()->scroll.smoothScrollTo(0,body.getHeight()));
        }),10);
        page.add(body,notes,0);
        sampled=ui.text(getString(R.string.device_info_reading_available_system_data),12,theme.muted,false);
        sampled.setGravity(Gravity.CENTER);page.add(body,sampled,14);

        ToolDock dock=new ToolDock(this,theme);root.addView(dock,new LinearLayout.LayoutParams(-1,-2));
        java.util.List<ToolDock.Item> steps=new java.util.ArrayList<>();
        steps.add(new ToolDock.Item(R.drawable.ic_storage_map,getString(R.string.device_storage),()->{setResult(SHOW_STORAGE);finish();}));
        steps.add(new ToolDock.Item(R.drawable.ic_battery,getString(R.string.device_usage),this::openBatteryUsage));
        steps.add(new ToolDock.Item(R.drawable.ic_copy,getString(R.string.device_copy),this::copyAll));
        dock.show(new ToolDock.Item(R.drawable.ic_refresh,getString(R.string.device_info_ui_refresh),()->request(true)),steps);

        scroll.setOnScrollChangeListener((v,x,y,previousX,previousY)->schedule());
        setContentView(root);
    }
    private TextView fact(LinearLayout line,int icon,int label,ProgressBar bar,Runnable open){
        LinearLayout card=column();page.inset(card,16,14);
        android.graphics.drawable.GradientDrawable fill=AppSheet.shape(theme.card,dp(24));
        card.setBackground(open==null?fill:new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(theme.line),fill,null));
        card.addView(page.shape(IconShape.of(this,theme,icon,38)),new LinearLayout.LayoutParams(dp(38),dp(38)));
        TextView name=text(getString(label),13,theme.muted);page.add(card,name,8);
        TextView value=ui.text(getString(R.string.device_unknown),16,theme.ink,true);page.add(card,value,2);
        if(bar!=null){bar.setMax(1000);page.add(card,bar,8);}
        if(open!=null){IconShape.springy(card);card.setOnClickListener(v->open.run());}
        LinearLayout.LayoutParams place=new LinearLayout.LayoutParams(0,-1,1);if(line.getChildCount()>0)place.setMarginStart(dp(8));
        line.addView(card,place);facts.put(getString(label),value);return value;
    }
    private void copyAll(){
        StringBuilder all=new StringBuilder(getString(R.string.device_info_battery)).append(": ").append(level.getText()).append(", ").append(chargeState.getText());
        for(java.util.Map.Entry<String,TextView> line:facts.entrySet())all.append("\n").append(line.getKey()).append(": ").append(line.getValue().getText());
        getSystemService(android.content.ClipboardManager.class).setPrimaryClip(android.content.ClipData.newPlainText(getString(R.string.device_info_device_info),all));
        android.widget.Toast.makeText(this,R.string.device_copied,android.widget.Toast.LENGTH_SHORT).show();
    }
    private static void share(ProgressBar bar,long available,long total){
        bar.setVisibility(total>0&&available>=0?View.VISIBLE:View.GONE);
        if(total>0)bar.setProgress((int)Math.round(1000d*(total-available)/total),true);
    }

    @Override protected void onResume(){super.onResume();visible=true;epoch++;request(true);}
    @Override protected void onPause(){
        visible=false;epoch++;fullPending=false;main.removeCallbacks(liveTick);live.setChecked(false);super.onPause();
    }
    @Override public void onWindowFocusChanged(boolean focused){
        super.onWindowFocusChanged(focused);schedule();
    }
    @Override protected void onDestroy(){closed=true;main.removeCallbacks(liveTick);reader.shutdownNow();super.onDestroy();}

    static Intent batteryUsageIntent(PackageManager manager){
        Intent action=new Intent(Intent.ACTION_POWER_USAGE_SUMMARY);
        ResolveInfo match=manager.resolveActivity(action,PackageManager.MATCH_DEFAULT_ONLY|PackageManager.MATCH_SYSTEM_ONLY);
        ActivityInfo activity=match==null?null:match.activityInfo;
        if(activity==null||!activity.exported||!activity.enabled||activity.applicationInfo==null
                ||(activity.applicationInfo.flags&(ApplicationInfo.FLAG_SYSTEM|ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))==0
                ||activity.packageName==null||activity.name==null||"android".equals(activity.packageName))return null;
        return action.setComponent(new ComponentName(activity.packageName,activity.name));
    }

    private void openBatteryUsage(){
        try{
            Intent action=batteryUsageIntent(getPackageManager());
            if(action!=null){startActivity(action);return;}
        }catch(RuntimeException unavailable){/* An OEM may not expose the action to this app. */}
        android.widget.Toast.makeText(this,DeviceInfoActivity.this.getString(R.string.device_info_open_battery_in_android_settings_to_see_app),android.widget.Toast.LENGTH_LONG).show();
    }

    private boolean canLive(){
        if(!visible||closed||live==null||!live.isChecked()||!hasWindowFocus()||chargingPanel==null)return false;
        Rect bounds=new Rect();
        // The label/last-sample area, not just a trailing line, must actually be in the viewport.
        return live.isShown()&&live.getGlobalVisibleRect(bounds)&&bounds.height()>=dp(24);
    }
    private void schedule(){
        main.removeCallbacks(liveTick);
        if(!running&&canLive())main.postDelayed(liveTick,2000);
    }
    private void request(boolean full){
        if(!visible||closed||(!full&&!canLive()))return;
        if(running){if(full)fullPending=true;return;}
        main.removeCallbacks(liveTick);running=true;
        final int generation=epoch, session=trendEpoch;Context app=getApplicationContext();
        if(full)display();
        reader.execute(()->{
            DeviceSnapshot data=DeviceSnapshot.sample(app,full);
            main.post(()->{
                if(closed)return;
                running=false;
                boolean pending=fullPending;fullPending=false;
                if(visible&&generation==epoch&&(full||canLive()))show(data,full,session);
                if(visible&&pending)request(true);
                else schedule();
            });
        });
    }
    private void show(DeviceSnapshot sample,boolean full,int session){
        sampled.setText(getString(R.string.release_device_sampled,
                java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM).format(new Date(sample.time))));
        level.setText(sample.level==null?getString(R.string.device_unknown):getString(R.string.device_level,sample.level));
        charge.setVisibility(sample.level==null?View.GONE:View.VISIBLE);
        if(sample.level!=null)charge.setProgress(Math.round(sample.level),true);
        chargeState.setText(sample.chargeStatus(this));source.setText(sample.inputSource(this));
        current.setText(amps(sample.current));average.setText(amps(sample.average));
        voltage.setText(unit(sample.volts,"%.2f V"));temp.setText(unit(sample.temp,"%.1f °C"));
        health.setText(sample.batteryCondition(this));eta.setText(sample.batteryStatus==android.os.BatteryManager.BATTERY_STATUS_CHARGING&&sample.eta!=null?eta(sample.eta,sample.batteryStatus):"");
        if(!full&&session==trendEpoch&&canLive()){
            trend.add(sample.current);
            updateTrend();
        }
        if(!full)return;
        share(memoryBar,sample.availableRam,sample.totalRam);share(storageBar,sample.availableStorage,sample.totalStorage);
        memory.setText(capacity(sample.availableRam,sample.totalRam));
        memoryStatus.setText(!sample.ramHealthKnown?getString(R.string.device_unknown):sample.lowMemory?DeviceInfoActivity.this.getString(R.string.device_info_low_memory_reported):DeviceInfoActivity.this.getString(R.string.device_info_normal));
        storage.setText(capacity(sample.availableStorage,sample.totalStorage));
        thermal.setText(sample.thermalStatus(this));
    }
    private void updateTrend(){
        double[] samples=trend.snapshot();
        double[] range=BatteryTrend.range(samples);
        trendView.show(samples);
        int known=0;
        for(double reading:samples)if(Double.isFinite(reading))known++;
        trendSummary.setText(samples.length==0?getString(R.string.battery_trend_waiting):
                range==null?getString(R.string.battery_trend_unknown):
                getResources().getQuantityString(R.plurals.battery_trend_range,known,amps(range[0]),amps(range[1]),known));
    }
    private void display(){
        try{
            Display shown=Build.VERSION.SDK_INT>=30?getDisplay():getWindowManager().getDefaultDisplay();
            Display.Mode active=shown==null?null:shown.getMode();
            if(active==null||active.getPhysicalWidth()<=0||active.getPhysicalHeight()<=0)mode.setText(getString(R.string.device_unknown));
            else{
                float rate=active.getRefreshRate();
                String size=String.format(Locale.getDefault(),"%d × %d",active.getPhysicalWidth(),active.getPhysicalHeight());
                mode.setText(getString(R.string.ui_pair_lines,size,Float.isFinite(rate)&&rate>0
                        ?String.format(Locale.getDefault(),"%.0f Hz",rate):getString(R.string.release_refresh_unknown)));
            }
            int density=getResources().getDisplayMetrics().densityDpi;
            dpi.setText(density>0?DeviceInfoActivity.this.getString(R.string.device_info_dpi, density):getString(R.string.device_unknown));
        }catch(RuntimeException unavailable){mode.setText(getString(R.string.device_unknown));dpi.setText(getString(R.string.device_unknown));}
    }
    private String amps(Double reading){
        if(reading==null)return getString(R.string.device_unknown);
        if(reading==0d)return DeviceInfoActivity.this.getString(R.string.battery_0_ma_reported);
        return String.format(Locale.getDefault(),Math.abs(reading)<1?"%+.3f mA":"%+.1f mA",reading);
    }
    private String unit(Double reading,String format){
        return reading==null?getString(R.string.device_unknown):String.format(Locale.getDefault(),format,reading);
    }
    private String eta(Long minutes,int status){
        if(status==android.os.BatteryManager.BATTERY_STATUS_FULL)return DeviceInfoActivity.this.getString(R.string.battery_full);
        if(status==android.os.BatteryManager.BATTERY_STATUS_DISCHARGING
                ||status==android.os.BatteryManager.BATTERY_STATUS_NOT_CHARGING)return DeviceInfoActivity.this.getString(R.string.battery_not_charging);
        if(minutes==null)return Build.VERSION.SDK_INT<28?DeviceInfoActivity.this.getString(R.string.battery_unavailable_on_android_8):getString(R.string.device_unknown);
        long h=minutes/60,m=minutes%60;
        return h>0?getString(R.string.device_charge_hours,h,m):getString(R.string.device_charge_minutes,m);
    }
    private String capacity(long available,long total){
        return available<0||total<=0?getString(R.string.device_unknown):getString(R.string.device_free_of,MainActivity.size(available),MainActivity.size(total));
    }
    private String known(String raw){
        return raw==null||raw.trim().isEmpty()||"unknown".equalsIgnoreCase(raw.trim())?getString(R.string.device_unknown):raw;
    }

    private LinearLayout section(LinearLayout parent,int icon,String name){
        LinearLayout card=column();page.inset(card,18,14);card.setBackground(page.panel());page.add(parent,card,10);
        LinearLayout top=page.row();top.addView(page.shape(IconShape.of(this,theme,icon,38)),new LinearLayout.LayoutParams(dp(38),dp(38)));
        TextView header=ui.text(name,16,theme.ink,true);header.setPaddingRelative(dp(12),0,0,0);ui.heading(header);top.addView(header);
        page.add(card,top,0);return card;
    }
    private TextView row(LinearLayout parent,String label){
        LinearLayout pair=new LinearLayout(this);pair.setGravity(Gravity.CENTER_VERTICAL);pair.setPadding(0,dp(6),0,dp(6));
        pair.addView(text(label,14,theme.muted),new LinearLayout.LayoutParams(-2,-2));
        TextView value=ui.text(getString(R.string.device_unknown),14,theme.ink,true);value.setGravity(Gravity.END);
        value.setPaddingRelative(dp(12),0,0,0);pair.addView(value,new LinearLayout.LayoutParams(0,-2,1));
        parent.addView(pair,new LinearLayout.LayoutParams(-1,-2));facts.put(label,value);return value;
    }
    private void explain(LinearLayout card,String tip){
        TextView note=text(tip,13,theme.muted);note.setPadding(0,dp(8),0,0);card.addView(note);
    }
    private LinearLayout column(){return ui.column();}
    private TextView text(String label,int size,int color){return ui.text(label,size,color,false);}
    private android.graphics.drawable.GradientDrawable switchTrack(int[][] states,int[] tones){
        android.graphics.drawable.GradientDrawable track=AppSheet.shape(tones[0],dp(12));
        track.setColor(new ColorStateList(states,tones));track.setSize(dp(42),dp(22));return track;
    }
    private android.graphics.drawable.GradientDrawable switchThumb(int[][] states,int[] tones){
        android.graphics.drawable.GradientDrawable thumb=AppSheet.shape(tones[0],dp(9));
        thumb.setSize(dp(18),dp(18));thumb.setColor(new ColorStateList(states,tones));
        thumb.setStroke(dp(1),theme.line);return thumb;
    }
    private int dp(int value){return ui.dp(value);}
}
