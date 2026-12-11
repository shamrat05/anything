package dev.fastsearch.android;

/** Pure UI state checks. This class has no terminal, clipboard or process authority. */
final class WorkbenchOutputPolicy {
    static final int MAX_COPY_CHARS=64*1024;
    private WorkbenchOutputPolicy(){}

    static boolean copyable(CharSequence output){
        return output!=null&&output.length()>0&&output.length()<=MAX_COPY_CHARS;
    }

    static String copySnapshot(boolean foreground,boolean focused,boolean displayed,CharSequence output){
        return foreground&&focused&&displayed&&copyable(output)?output.toString():null;
    }

    static boolean replaceTranscript(int displayedVersion,int latestVersion,boolean selectionActive){
        return displayedVersion!=latestVersion&&!selectionActive;
    }

    static boolean nearEnd(int contentHeight,int viewportHeight,int top,int threshold){
        return (long)contentHeight-viewportHeight-top<=threshold;
    }
}
