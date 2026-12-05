package androidx.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/** Compile-only API marker for the standalone host harness, which runs without AndroidX. */
@Retention(RetentionPolicy.CLASS)
public @interface RequiresApi {
    int value();
}
