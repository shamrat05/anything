package dev.fastsearch.android;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.PowerManager;
import android.os.StatFs;

import dev.fastsearch.core.BatteryReadings;

final class DeviceSnapshot {
    static final String UNKNOWN="Unknown";
    final long time=System.currentTimeMillis();
    int batteryStatus=BatteryManager.BATTERY_STATUS_UNKNOWN,plugSource=-1,health=BatteryManager.BATTERY_HEALTH_UNKNOWN;
    Integer level;
    Double current,average,volts,temp;
    private boolean wholeUnits;
    Long eta;
    long totalRam=-1,availableRam=-1,totalStorage=-1,availableStorage=-1;
    boolean lowMemory;
    boolean ramHealthKnown;
    int thermal=-1;

    static DeviceSnapshot sample(Context app,boolean full){
        DeviceSnapshot next=new DeviceSnapshot();
        next.battery(app);
        if(full){next.memory(app);next.storage();next.thermal(app);}
        return next;
    }
    private void battery(Context app){
        boolean present=true;
        try{
            // System sticky only; passing a null receiver does not keep a registration.
            Intent sticky=app.registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if(sticky!=null){
                present=sticky.getBooleanExtra(BatteryManager.EXTRA_PRESENT,true);
                if(present){
                    batteryStatus=sticky.getIntExtra(BatteryManager.EXTRA_STATUS,BatteryManager.BATTERY_STATUS_UNKNOWN);
                    plugSource=sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED,-1);
                    health=sticky.getIntExtra(BatteryManager.EXTRA_HEALTH,BatteryManager.BATTERY_HEALTH_UNKNOWN);
                    level=BatteryReadings.percent(sticky.getIntExtra(BatteryManager.EXTRA_LEVEL,-1),
                            sticky.getIntExtra(BatteryManager.EXTRA_SCALE,-1));
                    int voltage=sticky.getIntExtra(BatteryManager.EXTRA_VOLTAGE,0);
                    // Some makers send whole volts here, and milliamps below, where Android asks for smaller units.
                    wholeUnits=voltage>0&&voltage<30;
                    volts=wholeUnits?Double.valueOf(voltage):BatteryReadings.volts(voltage);
                    temp=BatteryReadings.celsius(sticky.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,Integer.MIN_VALUE));
                }
            }
        }catch(RuntimeException unsupported){/* Show unknown per unavailable value. */}
        if(!present)return;
        try{
            BatteryManager manager=app.getSystemService(BatteryManager.class);
            if(manager==null)return;
            current=BatteryReadings.milliamps(property(manager,BatteryManager.BATTERY_PROPERTY_CURRENT_NOW));
            average=BatteryReadings.milliamps(property(manager,BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE));
            if(wholeUnits){
                if(current!=null)current*=1000;
                if(average!=null)average*=1000;
            }
            if(Build.VERSION.SDK_INT>=28&&batteryStatus==BatteryManager.BATTERY_STATUS_CHARGING)
                eta=BatteryReadings.remainingMinutes(manager.computeChargeTimeRemaining(),true);
        }catch(RuntimeException unavailable){/* Never substitute adapter wattage or an inferred number. */}
    }
    private static long property(BatteryManager manager,int property){
        try{return manager.getLongProperty(property);}
        catch(RuntimeException failure){return BatteryReadings.UNKNOWN_CURRENT;}
    }
    private void memory(Context app){
        try{
            ActivityManager am=app.getSystemService(ActivityManager.class);
            if(am==null)return;
            ActivityManager.MemoryInfo memory=new ActivityManager.MemoryInfo();am.getMemoryInfo(memory);
            if(memory.totalMem>0){
                totalRam=memory.totalMem;
                if(memory.availMem>=0&&memory.availMem<=totalRam)availableRam=memory.availMem;
                lowMemory=memory.lowMemory;ramHealthKnown=true;
            }
        }catch(RuntimeException ignore){/* Unknown */}
    }
    private void storage(){
        try{
            StatFs disk=new StatFs(Environment.getDataDirectory().getAbsolutePath());
            long total=disk.getTotalBytes(),free=disk.getAvailableBytes();
            if(total>0){totalStorage=total;if(free>=0&&free<=total)availableStorage=free;}
        }catch(RuntimeException ignore){/* Unknown */}
    }
    private void thermal(Context app){
        if(Build.VERSION.SDK_INT<29)return;
        try{
            PowerManager pm=app.getSystemService(PowerManager.class);
            if(pm!=null)thermal=pm.getCurrentThermalStatus();
        }catch(RuntimeException ignore){/* Unknown */}
    }
    String chargeStatus(android.content.Context context){
        switch(batteryStatus){
            case BatteryManager.BATTERY_STATUS_CHARGING:return context.getString(R.string.battery_charging);
            case BatteryManager.BATTERY_STATUS_DISCHARGING:return context.getString(R.string.battery_discharging);
            case BatteryManager.BATTERY_STATUS_NOT_CHARGING:return context.getString(R.string.battery_not_charging);
            case BatteryManager.BATTERY_STATUS_FULL:return context.getString(R.string.battery_full);
            default:return context.getString(R.string.device_unknown);
        }
    }
    String inputSource(android.content.Context context){
        switch(plugSource){
            case 0:return context.getString(R.string.battery_unplugged);
            case BatteryManager.BATTERY_PLUGGED_AC:return context.getString(R.string.battery_ac_adapter);
            case BatteryManager.BATTERY_PLUGGED_USB:return context.getString(R.string.battery_usb);
            case BatteryManager.BATTERY_PLUGGED_WIRELESS:return context.getString(R.string.battery_wireless);
            case BatteryManager.BATTERY_PLUGGED_DOCK:return context.getString(R.string.battery_dock);
            default:return context.getString(R.string.device_unknown);
        }
    }
    String batteryCondition(android.content.Context context){
        switch(health){
            case BatteryManager.BATTERY_HEALTH_GOOD:return context.getString(R.string.battery_good_system_flag);
            case BatteryManager.BATTERY_HEALTH_OVERHEAT:return context.getString(R.string.battery_overheated);
            case BatteryManager.BATTERY_HEALTH_DEAD:return context.getString(R.string.battery_battery_fault);
            case BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE:return context.getString(R.string.battery_over_voltage);
            case BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE:return context.getString(R.string.battery_unspecified_fault);
            case BatteryManager.BATTERY_HEALTH_COLD:return context.getString(R.string.battery_cold);
            default:return context.getString(R.string.device_unknown);
        }
    }
    String thermalStatus(android.content.Context context){
        switch(thermal){
            case PowerManager.THERMAL_STATUS_NONE:return context.getString(R.string.battery_no_throttling_reported);
            case PowerManager.THERMAL_STATUS_LIGHT:return context.getString(R.string.battery_light_throttling);
            case PowerManager.THERMAL_STATUS_MODERATE:return context.getString(R.string.battery_moderate_throttling);
            case PowerManager.THERMAL_STATUS_SEVERE:return context.getString(R.string.battery_severe_throttling);
            case PowerManager.THERMAL_STATUS_CRITICAL:return context.getString(R.string.battery_critical_throttling);
            case PowerManager.THERMAL_STATUS_EMERGENCY:return context.getString(R.string.battery_emergency);
            case PowerManager.THERMAL_STATUS_SHUTDOWN:return context.getString(R.string.battery_shutdown);
            default:return Build.VERSION.SDK_INT<29?context.getString(R.string.device_snapshot_detail_unavailable_on_android_8_9):UNKNOWN;
        }
    }
}
