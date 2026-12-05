package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;

import java.io.PrintWriter;
import java.io.StringWriter;

/** Verifies the direct home action in isolation without sending the test query to Google. */
public final class HomeWebSearchProbe extends Instrumentation {
    private boolean approved;

    @Override public void onCreate(Bundle options) {
        super.onCreate(options);
        approved = options != null && "synthetic-home-web-search".equals(options.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        Activity home = null;
        ActivityMonitor browser = null;
        int status = Activity.RESULT_CANCELED;
        try {
            Context app = getTargetContext();
            require(approved && BuildConfig.DEBUG
                    && "com.callcraftstudio.anything.homewebqa.fresh".equals(app.getPackageName()),
                    "isolated QA package required");
            browser = addMonitor(BrowserActivity.class.getName(),
                    new ActivityResult(Activity.RESULT_CANCELED, null), true);
            home = startActivitySync(new Intent(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            Activity screen = home;
            ActivityMonitor launch = browser;
            onUi(() -> {
                EditText query = screen.findViewById(R.id.query);
                View web = screen.findViewById(R.id.home_web_search);
                View clear = screen.findViewById(R.id.clear_search);
                ViewGroup field = (ViewGroup) query.getParent();
                require(field == web.getParent() && field == clear.getParent(), "actions share existing search row");
                android.widget.ImageView options=screen.findViewById(R.id.search_options);
                require(options.getImageTintList().getDefaultColor()==UiTheme.resolve(screen).glyphInk(),
                        "Search options retains the selected accent after state refresh");
                require(screen.findViewById(R.id.refresh).getParent()==screen.findViewById(R.id.overflow).getParent(),
                        "refresh and overflow share one capsule");
                require(screen.findViewById(R.id.sort).getParent()==screen.findViewById(R.id.search_options).getParent(),
                        "view controls share one capsule");
                query.setText("");
                require(web.getVisibility() == View.GONE, "empty query hides web action");
                require(screen.findViewById(R.id.refresh).getVisibility() == View.VISIBLE, "refresh is initially visible");
                query.setText("Anything QA example");
                require(web.getVisibility() == View.VISIBLE, "typed phrase exposes direct action");
                require(screen.getString(R.string.home_search_google).contentEquals(web.getContentDescription()),
                        "Google action is labeled");
                require(launch.getHits() == 0, "typing does not launch the browser");
                require(query.getPaddingEnd() >= web.getLayoutParams().width + clear.getLayoutParams().width,
                        "query text does not extend underneath actions");
                require(web.performClick() && launch.getHits() == 1, "one tap routes to built-in browser");
                query.setText("example.org");
                require(web.getVisibility() == View.VISIBLE
                        && screen.getString(R.string.home_open_domain, "example.org").contentEquals(web.getContentDescription()),
                        "website action is distinct from Google search");
                query.setText("/storage/emulated/0/Download/demo.pdf");
                require(web.getVisibility() == View.GONE && launch.getHits() == 1,
                        "local path does not offer or launch web search");
                query.setText("");
                require(screen.findViewById(R.id.refresh).getVisibility() == View.VISIBLE, "clearing restores refresh");
                require(screen.findViewById(R.id.browse_locations).performClick(), "sidebar has a direct entry");
                StorageDrawer drawer = visibleDrawer(screen);
                try {
                    View tools = drawer.findAction("Anything tools");
                    require(tools != null && tools.isShown() && tools.isClickable(), "tools stays reachable in the drawer");
                    require(tools.getMinimumHeight() >= DesignSystem.dp(screen, 48), "primary action keeps its touch target");
                    require(drawer.findAction("Files") != null && drawer.findAction("Search") != null,
                            "shared storage and local search keep their destinations");
                } finally {
                    drawer.dismiss();
                }
            });
            verifySearchBarPosition(screen);
            result.putString("result", "PASS direct search, sidebar destinations, and movable Top/Bottom search row");
            result.putInt("screenWidthDp", app.getResources().getConfiguration().screenWidthDp);
            status = Activity.RESULT_OK;
        } catch (Throwable failure) {
            StringWriter trace = new StringWriter();
            failure.printStackTrace(new PrintWriter(trace));
            result.putString("failure", trace.toString());
        } finally {
            if (home != null) {
                Activity screen = home;
                runOnMainSync(screen::finish);
            }
            if (browser != null) removeMonitor(browser);
            finish(status, result);
        }
    }

    private void verifySearchBarPosition(Activity screen) {
        EditText search=screen.findViewById(R.id.query);
        View row=(View)field(screen,"searchBar");
        ViewGroup parent=(ViewGroup)row.getParent();
        android.content.SharedPreferences prefs=screen.getSharedPreferences("ui",Context.MODE_PRIVATE);
        boolean previous=prefs.getBoolean("searchBarAtBottom",false);
        try {
            setSearchPosition(screen,R.string.home_search_bar_top);
            onUi(() -> {
                require(parent.indexOfChild(row)==0,"top setting places the search row first");
                search.setText("Keep this local phrase");
            });
            setSearchPosition(screen,R.string.home_search_bar_bottom);
            waitForIdleSync();
            onUi(() -> {
                require(parent.indexOfChild(row)==parent.getChildCount()-1,"bottom setting places the same row last");
                require(screen.findViewById(R.id.query)==search&&"Keep this local phrase".contentEquals(search.getText()),
                        "same field and query survive moving the toolbar");
                require(prefs.getBoolean("searchBarAtBottom",false),"bottom setting is saved");
                android.graphics.Rect visible=new android.graphics.Rect();
                require(row.getGlobalVisibleRect(visible)&&visible.height()>=DesignSystem.dp(screen,48),
                        "bottom toolbar remains fully touchable");
            });
            onUi(() -> screen.findViewById(R.id.overflow).performClick());
            waitForIdleSync();
            onUi(() -> {
                android.app.Dialog menu=(android.app.Dialog)field(screen,"navigationMenu");
                require(menu!=null&&menu.isShowing(),"bottom actions menu opens");
                View list=listIn(menu.getWindow().getDecorView());
                int[] anchor=new int[2], panel=new int[2];
                row.getLocationOnScreen(anchor);
                require(list!=null&&list.getHeight()>=DesignSystem.dp(screen,4*48),
                        "bottom actions can display at least four normal-height rows");
                list.getLocationOnScreen(panel);
                require(panel[1]+list.getHeight()<=anchor[1],
                        "the tall bottom menu opens above its trigger");
                menu.dismiss();
            });
        } finally {
            setSearchPosition(screen,previous?R.string.home_search_bar_bottom:R.string.home_search_bar_top);
        }
    }

    private void setSearchPosition(Activity screen,int destination) {
        runOnMainSync(() -> screen.findViewById(R.id.overflow).performClick());
        clickMenu(screen,R.string.app_appearance);
        clickMenu(screen,R.string.home_search_bar_position);
        clickMenu(screen,destination);
    }

    private void clickMenu(Activity screen,int label) {
        waitForIdleSync();
        onUi(() -> {
            android.app.Dialog menu=(android.app.Dialog)field(screen,"navigationMenu");
            require(menu!=null&&menu.isShowing(),"appearance menu is visible");
            android.widget.AbsListView list=(android.widget.AbsListView)listIn(menu.getWindow().getDecorView());
            require(list!=null,"appearance menu has its native list");
            String target=screen.getString(label);
            android.widget.ListAdapter adapter=list.getAdapter();
            for(int position=0;position<adapter.getCount();position++){
                Object item=adapter.getItem(position);
                if(item instanceof android.view.MenuItem&&target.contentEquals(((android.view.MenuItem)item).getTitle())){
                    View visible=list.getChildAt(position-list.getFirstVisiblePosition());
                    require(list.performItemClick(visible,position,adapter.getItemId(position)),"activate "+target);
                    return;
                }
            }
            throw new AssertionError("missing menu row "+target);
        });
    }

    private static View listIn(View view) {
        if(view instanceof android.widget.AbsListView)return view;
        if(view instanceof ViewGroup){
            ViewGroup group=(ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++){
                View match=listIn(group.getChildAt(i));
                if(match!=null)return match;
            }
        }
        return null;
    }

    private void onUi(Runnable action){
        java.util.concurrent.atomic.AtomicReference<Throwable> failure=new java.util.concurrent.atomic.AtomicReference<>();
        runOnMainSync(() -> {
            try{action.run();}catch(Throwable broken){failure.set(broken);}
        });
        if(failure.get()!=null)throw new AssertionError("Android UI probe failed",failure.get());
    }

    private static Object field(Activity home,String name) {
        try {
            java.lang.reflect.Field field=MainActivity.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(home);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError("Test view unavailable: "+name,error);
        }
    }

    private static StorageDrawer visibleDrawer(Activity home) {
        try {
            java.lang.reflect.Field field = MainActivity.class.getDeclaredField("storageDrawer");
            field.setAccessible(true);
            StorageDrawer drawer = (StorageDrawer) field.get(home);
            require(drawer != null && drawer.isShowing(), "sidebar dialog is visible");
            return drawer;
        } catch (ReflectiveOperationException error) {
            throw new AssertionError("sidebar state unavailable", error);
        }
    }

    private static void require(boolean success, String message) {
        if (!success) throw new AssertionError(message);
    }
}
