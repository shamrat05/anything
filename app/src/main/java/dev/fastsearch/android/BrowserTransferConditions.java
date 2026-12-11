package dev.fastsearch.android;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.SystemClock;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.util.function.Consumer;

/** Constraints saved with an Anything transfer, independent of WebView routing. */
final class BrowserTransferConditions {
    static final String WIFI_OPTION="wifiOnlyTransfers", BATTERY_OPTION="downloadMinimumBattery";
    static final String CHARGER_OPTION="downloadStartOnCharger";
    static final String WAIT_WIFI="Waiting for Wi-Fi", WAIT_BATTERY="Waiting for battery";
    static final String WAIT_CHARGER="Waiting for charger";
    private final ConnectivityManager connectivity;
    private final BatteryManager battery;
    private final Context powerContext;
    private final IntentFilter batteryStatus=new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
    final boolean wifiOnly,startOnCharger;
    final int minimumBattery;
    private boolean startPowerReady;
    private long nextBatteryRead;
    private int level=100;

    BrowserTransferConditions(Context context,boolean wifiOnly,int minimumBattery,boolean startOnCharger){
        this.wifiOnly=wifiOnly;
        this.startOnCharger=startOnCharger;
        this.minimumBattery=Math.max(0,Math.min(100,minimumBattery));
        connectivity=wifiOnly?context.getSystemService(ConnectivityManager.class):null;
        battery=minimumBattery>0?context.getSystemService(BatteryManager.class):null;
        powerContext=startOnCharger?context.getApplicationContext():null;
    }

    static BrowserTransferConditions current(Context context){
        android.content.SharedPreferences settings=context.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE);
        return new BrowserTransferConditions(context,settings.getBoolean(WIFI_OPTION,false),
                settings.getInt(BATTERY_OPTION,0),settings.getBoolean(CHARGER_OPTION,false));
    }

    static boolean waiting(String message){
        return WAIT_WIFI.equals(message)||WAIT_BATTERY.equals(message)||WAIT_CHARGER.equals(message)
                ||"Waiting for server".equals(message);
    }

    synchronized void beginRun(){startPowerReady=false;}

    private synchronized boolean powerAllowsStart(){
        if(powerContext==null||startPowerReady)return true;
        Intent current=powerContext.registerReceiver(null,batteryStatus);
        startPowerReady=current!=null&&current.getIntExtra(BatteryManager.EXTRA_PLUGGED,0)>0;
        return startPowerReady;
    }

    boolean canRetryWhenInterrupted(){return wifiOnly||minimumBattery>0;}

    BrowserPublicTls.Route awaitRoute(BrowserDownloadProtocol.Gate gate,Consumer<String> waiting)throws IOException{
        for(;;){
            awaitBattery(gate,waiting);
            gate.check();
            Network network=wifiOnly?activeWifi():null;
            if(wifiOnly&&network==null)waiting.accept(WAIT_WIFI);
            else if(!powerAllowsStart())waiting.accept(WAIT_CHARGER);
            else if(!wifiOnly)return null;
            else return new BrowserPublicTls.Route(){
                @Override public InetAddress[] resolve(String host)throws IOException{
                    verify(network);
                    return network.getAllByName(host);
                }
                @Override public void bind(Socket raw)throws IOException{
                    verify(network);
                    network.bindSocket(raw);
                }
            };
            sleep();
        }
    }

    boolean awaitBattery(BrowserDownloadProtocol.Gate gate,Consumer<String> waiting)throws IOException{
        if(battery==null)return false;
        boolean waited=false;
        while(belowBatteryMinimum()){
            gate.check();
            waited=true;
            waiting.accept(WAIT_BATTERY);
            sleep();
        }
        return waited;
    }

    synchronized boolean belowBatteryMinimum(){
        if(battery==null)return false;
        long now=SystemClock.elapsedRealtime();
        if(now>=nextBatteryRead){
            int value=battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
            level=value>=0&&value<=100?value:100;
            nextBatteryRead=now+500;
        }
        return level<minimumBattery;
    }

    private static void sleep()throws IOException{
        try{Thread.sleep(500);}
        catch(InterruptedException interrupted){
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("The download was interrupted.");
        }
    }

    private void verify(Network network)throws SocketException{
        if(!network.equals(activeWifi()))throw new SocketException("The Wi-Fi route changed.");
    }

    private Network activeWifi(){
        Network current=connectivity==null?null:connectivity.getActiveNetwork();
        NetworkCapabilities capabilities=current==null?null:connectivity.getNetworkCapabilities(current);
        // A VPN can change its upstream without changing the Network. Require a direct Wi-Fi route.
        return capabilities!=null&&capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                &&!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                &&capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)?current:null;
    }
}
