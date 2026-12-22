package dev.fastsearch.android;

import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.health.connect.AggregateRecordsGroupedByPeriodResponse;
import android.health.connect.AggregateRecordsRequest;
import android.health.connect.HealthConnectException;
import android.health.connect.HealthConnectManager;
import android.health.connect.LocalTimeRangeFilter;
import android.health.connect.datatypes.StepsRecord;
import android.os.OutcomeReceiver;

import java.time.LocalDate;
import java.time.Period;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.function.Consumer;

/** Steps a watch, a band or another app put into Android's Health Connect. Read on the phone, for the card that shows them. */
final class HealthSteps {
    private static final String PERMISSION = "android.permission.health.READ_STEPS";

    static boolean exists(Context context) {
        return android.os.Build.VERSION.SDK_INT >= 34 && TodayFeed.declared(context, PERMISSION) && context.getSystemService(Context.HEALTHCONNECT_SERVICE) != null;
    }
    static boolean allowed(Context context) { return context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED; }
    static void ask(Activity activity) { activity.requestPermissions(new String[]{PERMISSION}, StepCounter.REQUEST); }

    /** The last seven days, today last. Answers on a thread of its own, and not at all when nothing can be read. */
    @TargetApi(34)
    static void week(Context context, Consumer<int[]> found) {
        if (!exists(context) || !allowed(context)) return;
        LocalDate first = LocalDate.now().minusDays(6);
        AggregateRecordsRequest<Long> request = new AggregateRecordsRequest.Builder<Long>(new LocalTimeRangeFilter.Builder()
                .setStartTime(first.atStartOfDay()).setEndTime(first.plusDays(7).atStartOfDay()).build())
                .addAggregationType(StepsRecord.STEPS_COUNT_TOTAL).build();
        try {
            ((HealthConnectManager) context.getSystemService(Context.HEALTHCONNECT_SERVICE)).aggregateGroupByPeriod(request, Period.ofDays(1), Runnable::run,
                    new OutcomeReceiver<List<AggregateRecordsGroupedByPeriodResponse<Long>>, HealthConnectException>() {
                @Override public void onResult(List<AggregateRecordsGroupedByPeriodResponse<Long>> days) {
                    int[] week = new int[7];
                    for (AggregateRecordsGroupedByPeriodResponse<Long> day : days) {
                        Long steps = day.get(StepsRecord.STEPS_COUNT_TOTAL);
                        int at = (int) ChronoUnit.DAYS.between(first, day.getStartTime().toLocalDate());
                        if (steps != null && at >= 0 && at < 7) week[at] = (int) Math.min(Integer.MAX_VALUE, steps);
                    }
                    found.accept(week);
                }
                @Override public void onError(HealthConnectException unavailable) { /* The phone's own count stays. */ }
            });
        } catch (RuntimeException refused) { /* The phone's own count stays. */ }
    }
    private HealthSteps() {}
}
