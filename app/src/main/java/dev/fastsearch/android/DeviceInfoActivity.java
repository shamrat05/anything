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
    private ImageButton refresh;
    private TextView level,chargeState,source,current,average,voltage,temp,health,eta,memory,storage,memoryStatus,thermal,mode,dpi;

    @Override protected void onCreate(Bundle state){
        theme=UiTheme.apply(this);super.onCreate(state);theme.bars(this);ui=new ToolSurface(this,theme);
        LinearLayout root=column();root.setBackgroundColor(theme.surface);
        root.setOnApplyWindowInsetsListener((v,insets)->{
            v.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        LinearLayout bar=new LinearLayout(this);bar.setGravity(Gravity.CENTER_VERTICAL);bar.setBackgroundColor(theme.chrome);
        bar.setPaddingRelative(dp(12),dp(6),dp(12),dp(8));
        bar.addView(ui.iconButton(R.drawable.ic_back,DeviceInfoActivity.this.getString(R.string.device_info_ui_back),this::finish),new LinearLayout.LayoutParams(dp(48),dp(48)));
        TextView title=ui.text(DeviceInfoActivity.this.getString(R.string.device_info_device_info),20,theme.ink,true);ui.heading(title);
        title.setPaddingRelative(dp(12),dp(4),dp(8),dp(4));
        bar.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        refresh=ui.iconButton(R.drawable.ic_refresh,DeviceInfoActivity.this.getString(R.string.device_info_ui_refresh),()->request(true));
        refresh.setTag("device-refresh");
        bar.addView(refresh,new LinearLayout.LayoutParams(dp(48),dp(48)));
        AnythingNavigation.addHome(bar,this,theme);root.addView(bar);

        ScrollView scroll=new ScrollView(this);LinearLayout body=column();
        scroll.setFillViewport(true);
        body.setPadding(dp(14),dp(2),dp(14),dp(16));scroll.addView(body);
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout shortcuts=new LinearLayout(this);
        ui.addAction(shortcuts,ui.action(DeviceInfoActivity.this.getString(R.string.device_info_open_storage_overview),true,()->{setResult(SHOW_STORAGE);finish();}));
        ui.addAction(shortcuts,ui.action(DeviceInfoActivity.this.getString(R.string.device_info_android_battery_usage),false,this::openBatteryUsage));
        LinearLayout.LayoutParams shortcutsPlacement=new LinearLayout.LayoutParams(-1,-2);
        shortcutsPlacement.bottomMargin=dp(10);
        body.addView(shortcuts,shortcutsPlacement);

        LinearLayout battery=section(body,DeviceInfoActivity.this.getString(R.string.device_info_battery_and_charging));chargingPanel=battery;
        LinearLayout overview=column();overview.setPaddingRelative(dp(12),dp(8),dp(12),dp(10));
        overview.setBackground(AppSheet.shape(theme.selected,dp(14)));
        TextView batteryLabel=ui.text(DeviceInfoActivity.this.getString(R.string.device_info_battery),13,theme.muted,true);overview.addView(batteryLabel);
        LinearLayout glance=new LinearLayout(this);glance.setGravity(Gravity.CENTER_VERTICAL);
        level=ui.text(getString(R.string.device_unknown),28,theme.ink,true);
        glance.addView(level,new LinearLayout.LayoutParams(0,-2,1));
        chargeState=ui.text(getString(R.string.device_unknown),14,theme.ink,true);
        chargeState.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);chargeState.setPaddingRelative(dp(6),0,0,0);
        glance.addView(chargeState,new LinearLayout.LayoutParams(0,-2,1));overview.addView(glance);
        eta=row(overview,DeviceInfoActivity.this.getString(R.string.device_info_est_time_to_full));
        sampled=ui.text(DeviceInfoActivity.this.getString(R.string.device_info_reading_available_system_data),12,theme.muted,false);overview.addView(sampled);
        battery.addView(overview,new LinearLayout.LayoutParams(-1,-2));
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
        source=row(battery,DeviceInfoActivity.this.getString(R.string.device_info_power_source));
        current=row(battery,DeviceInfoActivity.this.getString(R.string.device_info_net_battery_current));
        average=row(battery,DeviceInfoActivity.this.getString(R.string.device_info_device_reported_average_current));
        voltage=row(battery,DeviceInfoActivity.this.getString(R.string.device_info_battery_voltage));
        temp=row(battery,DeviceInfoActivity.this.getString(R.string.device_info_battery_temperature));
        health=row(battery,DeviceInfoActivity.this.getString(R.string.device_info_battery_condition));
        explain(battery,DeviceInfoActivity.this.getString(R.string.device_info_ui_positive_current_enters_the_battery_negative_means_the));
        explain(battery,DeviceInfoActivity.this.getString(R.string.device_info_ui_the_estimate_comes_from_android_and_changes_with));

        LinearLayout device=section(body,DeviceInfoActivity.this.getString(R.string.device_info_device_and_android));
        row(device,DeviceInfoActivity.this.getString(R.string.device_info_manufacturer)).setText(known(Build.MANUFACTURER));
        row(device,DeviceInfoActivity.this.getString(R.string.device_info_model)).setText(known(Build.MODEL));
        row(device,DeviceInfoActivity.this.getString(R.string.device_info_android)).setText(getString(R.string.release_android_version,known(Build.VERSION.RELEASE),Build.VERSION.SDK_INT));
        row(device,DeviceInfoActivity.this.getString(R.string.device_info_security_patch)).setText(known(Build.VERSION.SECURITY_PATCH));
        if(Build.VERSION.SDK_INT>=31){
            String company=known(Build.SOC_MANUFACTURER),chip=known(Build.SOC_MODEL);
            row(device,DeviceInfoActivity.this.getString(R.string.device_info_processor)).setText(getString(R.string.device_unknown).equals(company)?chip:company+" · "+chip);
        }else row(device,DeviceInfoActivity.this.getString(R.string.device_info_processor)).setText(R.string.ui_model_unavailable_before_android_12);
        row(device,DeviceInfoActivity.this.getString(R.string.device_info_cpu_threads_available_to_app)).setText(String.valueOf(Runtime.getRuntime().availableProcessors()));
        String[] abis=Build.SUPPORTED_ABIS;
        row(device,DeviceInfoActivity.this.getString(R.string.device_info_supported_abis)).setText(abis==null||abis.length==0?getString(R.string.device_unknown):String.join(", ",abis));

        LinearLayout display=section(body,DeviceInfoActivity.this.getString(R.string.device_info_display));
        mode=row(display,DeviceInfoActivity.this.getString(R.string.device_info_active_display_mode));
        dpi=row(display,DeviceInfoActivity.this.getString(R.string.device_info_android_logical_density));
        explain(display,DeviceInfoActivity.this.getString(R.string.device_info_ui_active_resolution_and_nominal_refresh_rate_can_differ));

        LinearLayout capacity=section(body,DeviceInfoActivity.this.getString(R.string.device_info_memory_and_storage));
        memory=row(capacity,DeviceInfoActivity.this.getString(R.string.device_info_available_system_ram));
        memoryStatus=row(capacity,DeviceInfoActivity.this.getString(R.string.device_info_memory_pressure));
        storage=row(capacity,DeviceInfoActivity.this.getString(R.string.device_info_available_android_data_volume));
        explain(capacity,DeviceInfoActivity.this.getString(R.string.device_info_ui_available_ram_includes_reclaimable_memory_storage_reflects_android));
        LinearLayout heat=section(body,DeviceInfoActivity.this.getString(R.string.device_info_thermal));
        thermal=row(heat,DeviceInfoActivity.this.getString(R.string.device_info_system_thermal_status));
        explain(heat,DeviceInfoActivity.this.getString(R.string.device_info_ui_android_reports_throttling_severity_not_a_measured_cpu));

        scroll.setOnScrollChangeListener((v,x,y,previousX,previousY)->schedule());
        setContentView(root);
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
        main.removeCallbacks(liveTick);running=true;refresh.setEnabled(false);
        final int generation=epoch, session=trendEpoch;Context app=getApplicationContext();
        if(full)display();
        reader.execute(()->{
            DeviceSnapshot data=DeviceSnapshot.sample(app,full);
            main.post(()->{
                if(closed)return;
                running=false;refresh.setEnabled(visible);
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
        chargeState.setText(sample.chargeStatus(this));source.setText(sample.inputSource(this));
        current.setText(amps(sample.current));average.setText(amps(sample.average));
        voltage.setText(unit(sample.volts,"%.3f V"));temp.setText(unit(sample.temp,"%.1f °C"));
        health.setText(sample.batteryCondition(this));eta.setText(eta(sample.eta,sample.batteryStatus));
        if(!full&&session==trendEpoch&&canLive()){
            trend.add(sample.current);
            updateTrend();
        }
        if(!full)return;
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
                String size=String.format(Locale.getDefault(),"%d × %d px",active.getPhysicalWidth(),active.getPhysicalHeight());
                mode.setText(getString(R.string.ui_pair_inline,size,Float.isFinite(rate)&&rate>0
                        ?String.format(Locale.getDefault(),"%.1f Hz",rate):getString(R.string.release_refresh_unknown)));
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
        return bytes(available)+" / "+bytes(total);
    }
    private String bytes(long amount){
        if(amount<0)return getString(R.string.device_unknown);
        double value=amount;String[] units={"B","KiB","MiB","GiB","TiB"};int i=0;
        while(value>=1024&&i<units.length-1){value/=1024;i++;}
        return String.format(Locale.getDefault(),i==0?"%.0f %s":"%.1f %s",value,units[i]);
    }
    private String known(String raw){
        return raw==null||raw.trim().isEmpty()||"unknown".equalsIgnoreCase(raw.trim())?getString(R.string.device_unknown):raw;
    }

    private LinearLayout section(LinearLayout parent,String name){
        LinearLayout card=column();card.setPadding(dp(13),dp(10),dp(13),dp(12));
        card.setBackground(ui.panel());
        LinearLayout.LayoutParams place=new LinearLayout.LayoutParams(-1,-2);place.bottomMargin=dp(10);parent.addView(card,place);
        TextView header=ui.text(name,16,theme.ink,true);header.setPadding(0,0,0,dp(8));
        ui.heading(header);card.addView(header);return card;
    }
    private TextView row(LinearLayout parent,String label){
        LinearLayout pair=new LinearLayout(this);pair.setGravity(Gravity.CENTER_VERTICAL);
        pair.setPadding(0,dp(6),0,dp(6));
        TextView key=text(label,14,theme.muted);pair.addView(key,new LinearLayout.LayoutParams(0,-2,1));
        TextView value=ui.text(getString(R.string.device_unknown),14,theme.ink,true);value.setGravity(Gravity.END);
        value.setPaddingRelative(dp(6),0,0,0);pair.addView(value,new LinearLayout.LayoutParams(0,-2,1));
        parent.addView(pair,new LinearLayout.LayoutParams(-1,-2));return value;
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
