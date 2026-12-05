package dev.fastsearch.android;

import android.annotation.TargetApi;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.DynamicsProcessing;
import android.os.Build;

import dev.fastsearch.core.AudioPeakSession;

/**
 * Intended only for a dedicated Anything playback session in the Tools lab.
 * Not wired into a player, background owner, UI or stable setting.
 */
final class AndroidAudioPeakEffect implements AudioPeakSession.Factory {
    @Override public boolean supported(){
        return Build.VERSION.SDK_INT>=28&&Api28.available();
    }

    @Override public AudioPeakSession.Effect attach(int sessionId,int channels,AudioPeakSession.Preset preset,Runnable lost){
        if(Build.VERSION.SDK_INT<28||sessionId<=0||channels<1||channels>2)return null;
        return Api28.attach(sessionId,channels,preset,lost);
    }

    @androidx.annotation.RequiresApi(28)
    private static final class Api28 implements AudioPeakSession.Effect {
        private DynamicsProcessing local;
        private final AudioPeakSession.Preset expected;
        private boolean enabledByUs;
        private Api28(DynamicsProcessing nativeEffect,AudioPeakSession.Preset preset){local=nativeEffect;expected=preset;}
        static boolean available(){
            AudioEffect.Descriptor[] listed=AudioEffect.queryEffects();
            if(listed==null)return false;
            for(AudioEffect.Descriptor candidate:listed)if(candidate!=null
                    &&AudioEffect.EFFECT_TYPE_DYNAMICS_PROCESSING.equals(candidate.type)
                    &&AudioEffect.EFFECT_INSERT.equals(candidate.connectMode))return true;
            return false;
        }
        static AudioPeakSession.Effect attach(int sessionId,int channels,AudioPeakSession.Preset preset,Runnable lost){
            DynamicsProcessing.Limiter limiter=new DynamicsProcessing.Limiter(true,true,preset.linkGroup,
                    preset.attackMs,preset.releaseMs,preset.ratio,preset.thresholdDbfs,preset.makeupGainDb);
            DynamicsProcessing.Config config=new DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_TIME_RESOLUTION,channels,false,0,false,0,false,0,true)
                    .setInputGainAllChannelsTo(preset.inputGainDb).setLimiterAllChannelsTo(limiter).build();
            // Normal priority only; caller must verify session is owned by the active player.
            Api28 effect=new Api28(new DynamicsProcessing(0,sessionId,config),preset);
            boolean keep=false;
            try{
                DynamicsProcessing engine=effect.local;
                if(!engine.hasControl()||engine.getEnabled()||!effect.matches())return null;
                engine.setControlStatusListener((source,controlled)->{if(!controlled)lost.run();});
                engine.setEnableStatusListener((source,enabled)->{if(!enabled)lost.run();});
                if(engine.setEnabled(true)!=AudioEffect.SUCCESS)return null;
                effect.enabledByUs=true;
                if(!effect.healthy())return null;
                keep=true;return effect;
            }finally{if(!keep)effect.close();}
        }
        private boolean matches(){
            DynamicsProcessing p=local;
            DynamicsProcessing.Config cfg=p.getConfig();
            if(cfg.isPreEqInUse()||cfg.isMbcInUse()||cfg.isPostEqInUse()||!cfg.isLimiterInUse())return false;
            int count=p.getChannelCount();
            if(count<1||count>2)return false;
            for(int ch=0;ch<count;ch++){
                DynamicsProcessing.Limiter got=p.getLimiterByChannelIndex(ch);
                if(got==null||!got.isInUse()||!got.isEnabled()||got.getLinkGroup()!=expected.linkGroup
                        ||!near(got.getThreshold(),expected.thresholdDbfs)||!near(got.getRatio(),expected.ratio)
                        ||!near(got.getAttackTime(),expected.attackMs)||!near(got.getReleaseTime(),expected.releaseMs)
                        ||p.getInputGainByChannelIndex(ch)!=0f||got.getPostGain()!=0f)return false;
            }
            return true;
        }
        @Override public boolean healthy(){return local!=null&&local.hasControl()&&local.getEnabled()&&matches();}
        @Override public void close(){
            DynamicsProcessing owned=local;local=null;
            if(owned==null)return;
            try{
                owned.setControlStatusListener(null);owned.setEnableStatusListener(null);
                if(enabledByUs&&owned.hasControl()&&owned.getEnabled())owned.setEnabled(false);
            }finally{owned.release();}
        }
        private static boolean near(float actual,float wanted){return Math.abs(actual-wanted)<.02f;}
    }
}
