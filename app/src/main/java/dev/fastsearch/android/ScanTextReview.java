package dev.fastsearch.android;

/** One page's accepted recognition. Retry failures never replace the transcript under review. */
final class ScanTextReview {
    private String recognized;
    private Object retry;

    ScanTextReview(String recognized){
        if(recognized==null||recognized.trim().isEmpty())throw new IllegalArgumentException("No text to review.");
        this.recognized=recognized;
    }

    String original(){return recognized;}

    boolean changed(CharSequence edited){
        if(edited==null||recognized.length()!=edited.length())return true;
        for(int i=0;i<recognized.length();i++)if(recognized.charAt(i)!=edited.charAt(i))return true;
        return false;
    }

    Object beginRetry(){
        if(retry!=null)throw new IllegalStateException("Another recognition is still running.");
        return retry=new Object();
    }

    boolean completeRetry(Object token,String result){
        if(token==null||token!=retry)return false;
        retry=null;
        if(result==null||result.trim().isEmpty())return false;
        recognized=result;
        return true;
    }
}
