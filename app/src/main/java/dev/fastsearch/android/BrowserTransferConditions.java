package dev.fastsearch.android;

import android.content.Context;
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
    static final String WAIT_WIFI="Waiting for Wi-Fi", WAIT_BATTERY="Waiting for battery";
    private final ConnectivityManager connectivity;
    private final BatteryManager battery;
    final boolean wifiOnly;
    final int minimumBattery;
    private long nextBatteryRead;
    private int level=100;

    BrowserTransferConditions(Context context,boolean wifiOnly,int minimumBattery){
        this.wifiOnly=wifiOnly;
        this.minimumBattery=Math.max(0,Math.min(100,minimumBattery));
        connectivity=wifiOnly?context.getSystemService(ConnectivityManager.class):null;
        battery=minimumBattery>0?context.getSystemService(BatteryManager.class):null;
    }

    static BrowserTransferConditions current(Context context){
        android.content.SharedPreferences settings=context.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE);
        return new BrowserTransferConditions(context,settings.getBoolean(WIFI_OPTION,false),settings.getInt(BATTERY_OPTION,0));
    }

    static boolean waiting(String message){
        return WAIT_WIFI.equals(message)||WAIT_BATTERY.equals(message)||"Waiting for server".equals(message);
    }

    boolean canRetryWhenInterrupted(){return wifiOnly||minimumBattery>0;}

    BrowserPublicTls.Route awaitRoute(BrowserDownloadProtocol.Gate gate,Consumer<String> waiting)throws IOException{
        awaitBattery(gate,waiting);
        if(!wifiOnly)return null;
        for(;;){
            gate.check();
            Network network=activeWifi();
            if(network!=null)return new BrowserPublicTls.Route(){
                @Override public InetAddress[] resolve(String host)throws IOException{
                    verify(network);
                    return network.getAllByName(host);
                }
                @Override public void bind(Socket raw)throws IOException{
                    verify(network);
                    network.bindSocket(raw);
                }
            };
            waiting.accept(WAIT_WIFI);
            sleep();
            awaitBattery(gate,waiting);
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
