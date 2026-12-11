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
                    volts=BatteryReadings.volts(sticky.getIntExtra(BatteryManager.EXTRA_VOLTAGE,0));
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
    String chargeStatus(){
        switch(batteryStatus){
            case BatteryManager.BATTERY_STATUS_CHARGING:return "Charging";
            case BatteryManager.BATTERY_STATUS_DISCHARGING:return "Discharging";
            case BatteryManager.BATTERY_STATUS_NOT_CHARGING:return "Not charging";
            case BatteryManager.BATTERY_STATUS_FULL:return "Full";
            default:return UNKNOWN;
        }
    }
    String inputSource(){
        switch(plugSource){
            case 0:return "Unplugged";
            case BatteryManager.BATTERY_PLUGGED_AC:return "AC adapter";
            case BatteryManager.BATTERY_PLUGGED_USB:return "USB";
            case BatteryManager.BATTERY_PLUGGED_WIRELESS:return "Wireless";
            case BatteryManager.BATTERY_PLUGGED_DOCK:return "Dock";
            default:return UNKNOWN;
        }
    }
    String batteryCondition(){
        switch(health){
            case BatteryManager.BATTERY_HEALTH_GOOD:return "Good (system flag)";
            case BatteryManager.BATTERY_HEALTH_OVERHEAT:return "Overheated";
            case BatteryManager.BATTERY_HEALTH_DEAD:return "Battery fault";
            case BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE:return "Over-voltage";
            case BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE:return "Unspecified fault";
            case BatteryManager.BATTERY_HEALTH_COLD:return "Cold";
            default:return UNKNOWN;
        }
    }
    String thermalStatus(){
        switch(thermal){
            case PowerManager.THERMAL_STATUS_NONE:return "No throttling reported";
            case PowerManager.THERMAL_STATUS_LIGHT:return "Light throttling";
            case PowerManager.THERMAL_STATUS_MODERATE:return "Moderate throttling";
            case PowerManager.THERMAL_STATUS_SEVERE:return "Severe throttling";
            case PowerManager.THERMAL_STATUS_CRITICAL:return "Critical throttling";
            case PowerManager.THERMAL_STATUS_EMERGENCY:return "Emergency";
            case PowerManager.THERMAL_STATUS_SHUTDOWN:return "Shutdown";
            default:return Build.VERSION.SDK_INT<29?"Unavailable on Android 8–9":UNKNOWN;
        }
    }
}
