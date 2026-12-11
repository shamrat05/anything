package dev.fastsearch.android;

import java.util.Locale;

/** Conservative allow-list for duplicate Trash, separate from the read-only Cleaner filters. */
final class CleanerMediaRules {
    private CleanerMediaRules() {}

    static boolean publicMediaPath(String path,String volumeRoot){
        if(path==null||volumeRoot==null||!path.startsWith(volumeRoot+"/"))return false;
        String relative=path.substring(volumeRoot.length()+1);
        String[] names=relative.split("/",-1);
        if(names.length<2||names.length>48)return false;
        switch(names[0].toLowerCase(Locale.ROOT)){
            case "dcim":case "pictures":case "movies":case "music":
            case "download":case "downloads":case "podcasts":case "audiobooks":case "recordings":break;
            default:return false;
        }
        for(String raw:names){
            if(raw.isEmpty()||raw.length()>255||raw.startsWith(".")||raw.startsWith("$"))return false;
            for(int i=0;i<raw.length();i++){
                char ch=raw.charAt(i);
                if(ch=='\\'||Character.isISOControl(ch)||Character.getType(ch)==Character.FORMAT)return false;
            }
            String name=raw.toLowerCase(Locale.ROOT);
            if(name.endsWith(".bak")||name.endsWith(".old")||name.endsWith(".orig")
                    ||name.endsWith(".swp")||name.endsWith(".swo")||name.endsWith(".swx")||name.endsWith("~"))return false;
            for(String part:name.split("[^a-z0-9]+"))if(protectedToken(part))return false;
        }
        return true;
    }

    private static boolean protectedToken(String token){
        switch(token){
            case "backup":case "backups":case "restore":case "restored":case "recovery":case "archives":
            case "original":case "originals":case "vault":case "important":case "keep":
            case "private":case "secure":case "trash":case "trashed":case "recycle":
            case "recyclebin":case "android":return true;
            default:return false;
        }
    }

    static boolean usableRow(String expectedPath,String actualPath,String expectedName,String displayName,
                             long size,long actualSize,long id,long added,long updated,
                             int pending,int trashed,int favorite,boolean metadataValid){
        return metadataValid&&id>0&&added>0&&updated>=added&&size>0&&size==actualSize
                &&pending==0&&trashed==0&&favorite==0
                &&expectedPath.equals(actualPath)&&expectedName.equals(displayName);
    }

    /**
     * Only accept the Android MediaProvider's generated, same-directory Trash name for the
     * original public-media leaf. Do not search for hidden files or normalize a provider path.
     */
    static boolean generatedTrashPath(String volumeRoot,String originalPath,String originalName,
                                      String movedPath,String movedName,long expires){
        if(volumeRoot==null||volumeRoot.length()>256||!volumeRoot.startsWith("/storage/")
                ||originalPath==null||originalPath.length()>4096||movedPath==null||movedPath.length()>4096
                ||originalName==null||originalName.isEmpty()||originalName.length()>255
                ||!originalName.equals(movedName)||expires<=0
                ||!publicMediaPath(originalPath,volumeRoot))return false;
        int slash=originalPath.lastIndexOf('/');
        if(!originalName.equals(originalPath.substring(slash+1)))return false;
        String generated=".trashed-"+expires+"-"+originalName;
        // Unchanged original basename is intentional: shortened or vendor-specific names are unknown.
        return generated.getBytes(java.nio.charset.StandardCharsets.UTF_8).length<=255
                &&movedPath.equals(originalPath.substring(0,slash+1)+generated);
    }

    static boolean receiptObservationUnchanged(boolean exactRow,String expectedVersion,String currentVersion){
        return exactRow&&expectedVersion!=null&&!expectedVersion.isEmpty()&&expectedVersion.equals(currentVersion);
    }

    static boolean verifiedTrash(String expectedVersion,String version,long expectedAdded,long added,
                                 long expectedId,long id,String expectedPath,String currentPath,
                                 int pending,int trashed){
        return expectedVersion!=null&&expectedVersion.equals(version)&&expectedAdded>0&&expectedAdded==added
                &&expectedId>0&&expectedId==id&&pending==0&&trashed==1
                &&currentPath!=null&&!currentPath.isEmpty()&&!expectedPath.equals(currentPath);
    }
}
