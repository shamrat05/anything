package dev.fastsearch.android;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Small strict JSON reader for one already byte-bounded provider response. */
final class SubdlJson {
    private final String input;
    private int at,nodes;
    private SubdlJson(String input){this.input=input;}
    static Object read(String input)throws IOException{
        SubdlJson json=new SubdlJson(input);
        Object value=json.value(0);json.space();
        if(json.at!=input.length())throw bad();
        return value;
    }
    private Object value(int depth)throws IOException{
        if(depth>20||++nodes>20_000)throw bad();
        space();if(at>=input.length())throw bad();
        char c=input.charAt(at);
        if(c=='{'){
            at++;Map<String,Object> values=new LinkedHashMap<>();
            if(take('}'))return values;
            do{
                space();String name=string();if(!take(':')||values.containsKey(name))throw bad();
                values.put(name,value(depth+1));
                if(take('}'))return values;
            }while(take(','));
            throw bad();
        }
        if(c=='['){
            at++;List<Object> values=new ArrayList<>();
            if(take(']'))return values;
            do{values.add(value(depth+1));if(take(']'))return values;}while(take(','));
            throw bad();
        }
        if(c=='"')return string();
        if(input.startsWith("true",at)){at+=4;return Boolean.TRUE;}
        if(input.startsWith("false",at)){at+=5;return Boolean.FALSE;}
        if(input.startsWith("null",at)){at+=4;return null;}
        int begin=at;
        if(c=='-')at++;
        if(at<input.length()&&input.charAt(at)=='0')at++;
        else if(digits()==0)throw bad();
        boolean fraction=false;
        if(at<input.length()&&input.charAt(at)=='.'){at++;fraction=true;if(digits()==0)throw bad();}
        if(at<input.length()&&(input.charAt(at)=='e'||input.charAt(at)=='E')){
            fraction=true;at++;
            if(at<input.length()&&(input.charAt(at)=='+'||input.charAt(at)=='-'))at++;
            if(digits()==0)throw bad();
        }
        if(at-begin>40)throw bad();
        String token=input.substring(begin,at);
        if(fraction)return new Decimal(token); // not silently rounded to an integer
        try{return Long.valueOf(token);}catch(NumberFormatException unsupported){throw bad();}
    }
    private static final class Decimal {
        final String raw;
        Decimal(String raw){this.raw=raw;}
    }
    private int digits(){
        int start=at;
        while(at<input.length()&&input.charAt(at)>='0'&&input.charAt(at)<='9')at++;
        return at-start;
    }
    private String string()throws IOException{
        if(at>=input.length()||input.charAt(at++)!='"')throw bad();
        StringBuilder out=new StringBuilder();
        while(at<input.length()&&out.length()<=4096){
            char c=input.charAt(at++);
            if(c=='"')return validUnicode(out);
            if(c<32)throw bad();
            if(c=='\\'){
                if(at>=input.length())throw bad();
                switch(input.charAt(at++)){
                    case '"':c='"';break;
                    case '\\':c='\\';break;
                    case '/':c='/';break;
                    case 'b':c='\b';break;
                    case 'f':c='\f';break;
                    case 'n':c='\n';break;
                    case 'r':c='\r';break;
                    case 't':c='\t';break;
                    case 'u':
                        if(at+4>input.length())throw bad();
                        int point=0;
                        for(int i=0;i<4;i++){
                            char raw=input.charAt(at++);
                            int digit=raw>='0'&&raw<='9'?raw-'0':raw>='a'&&raw<='f'?raw-'a'+10:
                                    raw>='A'&&raw<='F'?raw-'A'+10:-1;
                            if(digit<0)throw bad();point=point*16+digit;
                        }
                        c=(char)point;break;
                    default:throw bad();
                }
            }
            out.append(c);
        }
        throw bad();
    }
    private static String validUnicode(StringBuilder string)throws IOException{
        for(int i=0;i<string.length();i++){
            char c=string.charAt(i);
            if(Character.isHighSurrogate(c)){
                if(++i>=string.length()||!Character.isLowSurrogate(string.charAt(i)))throw bad();
            }else if(Character.isLowSurrogate(c))throw bad();
        }
        return string.toString();
    }
    private void space(){
        while(at<input.length()){
            char c=input.charAt(at);
            if(c!=' '&&c!='\r'&&c!='\n'&&c!='\t')return;
            at++;
        }
    }
    private boolean take(char expected){space();if(at<input.length()&&input.charAt(at)==expected){at++;return true;}return false;}
    private static IOException bad(){return new IOException("SubDL returned unsupported search data.");}
}
