package dev.fastsearch.android;

import android.content.Context;
import android.content.Intent;

/** Narrow handoff between the app's own file context menu and non-exported tools. */
final class ToolContextFile {
    private static final String PATH="anything.tool.context.path", IDENTITY="anything.tool.context.identity";
    final String path,identity;

    private ToolContextFile(String path,String identity){this.path=path;this.identity=identity;}

    static Intent intent(Context context,Class<?> destination,String path,String expected,ToolInputPicker.Profile profile){
        if(!usableIdentity(expected)||profile==null||!ToolInputPicker.offer(context,path,profile))return null;
        return new Intent(context,destination).putExtra(PATH,path).putExtra(IDENTITY,expected);
    }
    static ToolContextFile take(Intent launch){
        if(launch==null)return null;
        final String path,expected;
        try{
            path=launch.getStringExtra(PATH);
            expected=launch.getStringExtra(IDENTITY);
        }catch(RuntimeException malformed){
            launch.removeExtra(PATH);launch.removeExtra(IDENTITY);
            return null;
        }
        launch.removeExtra(PATH);launch.removeExtra(IDENTITY);
        return path!=null&&usableIdentity(expected)?new ToolContextFile(path,expected):null;
    }
    private static boolean usableIdentity(String expected){
        return expected!=null&&!expected.isEmpty()&&expected.length()<=192;
    }
    ToolInputPicker.Selection capture(Context context,ToolInputPicker.Profile profile)throws Exception{
        return ToolInputPicker.capture(context,path,profile,identity);
    }
}
