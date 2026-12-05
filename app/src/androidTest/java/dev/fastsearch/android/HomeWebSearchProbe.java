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
            runOnMainSync(() -> {
                EditText query = screen.findViewById(R.id.query);
                View web = screen.findViewById(R.id.home_web_search);
                View clear = screen.findViewById(R.id.clear_search);
                ViewGroup field = (ViewGroup) query.getParent();
                require(field == web.getParent() && field == clear.getParent(), "actions share existing search row");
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
            });
            result.putString("result", "PASS inline Google and domain actions, no extra row or implicit outbound launch");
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

    private static void require(boolean success, String message) {
        if (!success) throw new AssertionError(message);
    }
}
