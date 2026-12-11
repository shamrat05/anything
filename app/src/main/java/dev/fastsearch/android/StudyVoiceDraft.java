package dev.fastsearch.android;

/** Review text is never a save. A snapshot can only append to the originally chosen side. */
final class StudyVoiceDraft {
    static final int MAX_DRAFT=600;
    private final String original;
    StudyVoiceDraft(String original){this.original=original;}
    boolean stillAt(String current){return original.equals(current);}

    String append(String current,String reviewed,int limit){
        if(!stillAt(current)||reviewed==null||reviewed.length()>MAX_DRAFT)return null;
        String text=reviewed.trim();
        if(text.isEmpty())return null;
        for(int at=0;at<text.length();){
            int cp=text.codePointAt(at);
            if(Character.isISOControl(cp)&&cp!='\n'&&cp!='\t'||cp>=0xd800&&cp<=0xdfff)return null;
            at+=Character.charCount(cp);
        }
        String separator=current.isEmpty()||Character.isWhitespace(current.charAt(current.length()-1))?"":"\n";
        return (long)current.length()+separator.length()+text.length()<=limit?current+separator+text:null;
    }
}
