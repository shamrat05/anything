package dev.fastsearch.android;

import java.util.Locale;

/** Strict voice eligibility; no default language, cross-language or uncertified engine fallback. */
final class StudyOfflineVoicePolicy {
    static int match(Locale requested,Locale candidate,boolean network,boolean verifiedInstalled){
        if(requested==null||candidate==null||network||!verifiedInstalled
                ||requested.getLanguage().isEmpty()||"und".equals(requested.getLanguage())
                ||!requested.getLanguage().equals(candidate.getLanguage()))return 0;
        String script=requested.getScript(), have=candidate.getScript();
        if(!script.isEmpty()&&!script.equals(have))return 0;
        if(requested.toLanguageTag().equals(candidate.toLanguageTag()))return 16;
        int score=1;
        if(!script.isEmpty()&&script.equals(have))score+=4;
        if(!requested.getCountry().isEmpty()&&requested.getCountry().equals(candidate.getCountry()))score+=2;
        return score;
    }
    private StudyOfflineVoicePolicy(){}
}
