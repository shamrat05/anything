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
            removeMonitor(browser);
            browser=null;
            verifyBrowserLocalSearch(app,screen);
            verifyDeleteReview(screen);
            result.putString("result", "PASS web/local search handoff, browser return, sidebar, and movable search row");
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

    private void verifyBrowserLocalSearch(Context app,Activity screen) {
        Activity actual=startActivitySync(BrowserActivity.openBrowser(app).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            onUi(()->{
                View fourCircles=byDescription(actual.getWindow().getDecorView(),
                        actual.getString(R.string.browser_workspace_page_actions));
                require(fourCircles instanceof android.widget.ImageButton,"browser actions use a native image button");
                android.content.SharedPreferences palette=actual.getSharedPreferences("ui",Context.MODE_PRIVATE);
                boolean saved=palette.contains(UiTheme.ACTION_COLOR_PREFERENCE);
                int before=palette.getInt(UiTheme.ACTION_COLOR_PREFERENCE,0);
                try {
                    palette.edit().putInt(UiTheme.ACTION_COLOR_PREFERENCE,before==1?3:1).apply();
                    callBrowserAccentRefresh(actual);
                    require(((android.widget.ImageButton)fourCircles).getImageTintList().getDefaultColor()
                            ==UiTheme.resolve(actual).glyphInk(),"the retained browser refreshes the shared icon accent");
                } finally {
                    if(saved)palette.edit().putInt(UiTheme.ACTION_COLOR_PREFERENCE,before).apply();
                    else palette.edit().remove(UiTheme.ACTION_COLOR_PREFERENCE).apply();
                    callBrowserAccentRefresh(actual);
                }
                require(fourCircles.performClick(),"four-circle page actions open");
                AppSheet menu=(AppSheet)field(actual,"pagePicker");
                require(menu!=null&&menu.isShowing()&&byText(menu.content,
                        actual.getString(R.string.navigation_back_to_anything))!=null,
                        "Back to Anything is inside the four-circle menu");
                menu.dismiss();
            });
            awaitWindow(actual::hasWindowFocus,"browser focus returns after closing four-circle menu");
            onUi(()->{
                ViewGroup addressChrome=(ViewGroup)field(actual,"addressChrome");
                require(addressChrome!=null,"real browser toolbar available");
                EditText address=(EditText)field(actual,"address");
                require(address.requestFocus(),"browser address accepts text focus");
                address.setText("synthetic file handoff.pdf");
                View local=byText(actual.getWindow().getDecorView(),actual.getString(R.string.navigation_search_device_files));
                require(local!=null&&local.isShown()&&local.performClick(),"typed browser text can be searched locally");
            });
            awaitWindow(()->{
                EditText query=screen.findViewById(R.id.query);
                return screen.hasWindowFocus()&&"synthetic file handoff.pdf".contentEquals(query.getText());
            },"Anything receives the exact file query after Android brings the existing window forward");
            onUi(()->{
                require(field(screen,"folderScope")==null,"browser file search is not scoped to a folder");
                require(!actual.isFinishing(),"browser stays open for return");
                require(AnythingNavigation.takeSearch(new Intent().putExtra("anything_internal_search_token","forged"))==null,
                        "external extras do not grant local search");
            });
        } finally {
            runOnMainSync(actual::finish);
        }
    }

    private void awaitWindow(java.util.function.BooleanSupplier condition,String message){
        long deadline=android.os.SystemClock.uptimeMillis()+4000;
        while(android.os.SystemClock.uptimeMillis()<deadline){
            java.util.concurrent.atomic.AtomicBoolean ready=new java.util.concurrent.atomic.AtomicBoolean();
            onUi(()->ready.set(condition.getAsBoolean()));
            if(ready.get())return;
            android.os.SystemClock.sleep(40);
        }
        throw new AssertionError(message);
    }

    private void callBrowserAccentRefresh(Activity browser){
        try {
            java.lang.reflect.Method method=BrowserActivity.class.getDeclaredMethod("refreshSharedAccent");
            method.setAccessible(true);
            method.invoke(browser);
        } catch(ReflectiveOperationException failure) {
            throw new AssertionError("browser accent refresh",failure);
        }
    }

    private void verifyDeleteReview(Activity activity) {
        final AppSheet[] sheet=new AppSheet[1];
        final android.widget.ListView[] list=new android.widget.ListView[1];
        try {
            onUi(()->{
                java.util.List<dev.fastsearch.core.FileEntry> chosen=new java.util.ArrayList<>();
                for(int i=1;i<=6;i++)chosen.add(new dev.fastsearch.core.FileEntry("/storage/emulated/0/QA folder "+i
                        +"/Same name "+i+".mp4",false,0,0));
                sheet[0]=new AppSheet(activity,"Synthetic review only");
                list[0]=FileSelectionReview.list(sheet[0],chosen);
                sheet[0].reviewList(list[0],sheet[0].dp(204));
                sheet[0].show();
            });
            waitForIdleSync();
            onUi(()->{
                require(list[0].getCount()==6,"the full selection is in the review list");
                list[0].setSelectionFromTop(5,0);
            });
            waitForIdleSync();
            onUi(()->{
                require(byText(list[0],"Same name 6.mp4")!=null&&byText(list[0],"/storage/emulated/0/QA folder 6")!=null,
                        "scrolling reveals the last file and its location");
            });
        }finally{
            if(sheet[0]!=null)runOnMainSync(sheet[0]::dismiss);
        }
    }

    private static View byDescription(View view,String name) {
        if(name.contentEquals(view.getContentDescription()==null?"":view.getContentDescription()))return view;
        if(view instanceof ViewGroup) {
            ViewGroup group=(ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++){
                View match=byDescription(group.getChildAt(i),name);
                if(match!=null)return match;
            }
        }
        return null;
    }

    private static View byText(View view,String name) {
        if(view instanceof android.widget.TextView && name.contentEquals(((android.widget.TextView)view).getText()))return view;
        if(view instanceof ViewGroup) {
            ViewGroup group=(ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++){
                View match=byText(group.getChildAt(i),name);
                if(match!=null)return match;
            }
        }
        return null;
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
            java.lang.reflect.Field field=home.getClass().getDeclaredField(name);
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
