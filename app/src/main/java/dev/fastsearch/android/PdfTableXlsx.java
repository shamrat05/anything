package dev.fastsearch.android;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Writes genuine SpreadsheetML cells rather than a snapshot or plain text with an .xlsx suffix. */
final class PdfTableXlsx {
    static final int MAX_BYTES=256<<10;
    static final String MIME="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String XML="<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>";
    private static final String SHEET="http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String REL="http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static final String PKG="http://schemas.openxmlformats.org/package/2006/relationships";
    private PdfTableXlsx(){}

    static byte[] write(PdfTableReconstruction.Table table)throws IOException{
        if(table.rows.isEmpty()||table.rows.size()>PdfTableReconstruction.MAX_ROWS||table.columns<2
                ||table.columns>PdfTableReconstruction.MAX_COLS)throw new IOException("Table exceeds the workbook limit.");
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        try(ZipOutputStream zip=new ZipOutputStream(out)){
            part(zip,"[Content_Types].xml", "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                    +"<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                    +"<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                    +"<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>"
                    +"<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/></Types>");
            part(zip,"_rels/.rels",relationships("officeDocument","xl/workbook.xml"));
            part(zip,"xl/workbook.xml","<workbook xmlns=\""+SHEET+"\" xmlns:r=\""+REL
                    +"\"><sheets><sheet name=\"PDF table\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
            part(zip,"xl/_rels/workbook.xml.rels",relationships("worksheet","worksheets/sheet1.xml"));
            StringBuilder grid=new StringBuilder("<worksheet xmlns=\"").append(SHEET).append("\"><dimension ref=\"A1:")
                    .append((char)('A'+table.columns-1)).append(table.rows.size()).append("\"/><sheetData>");
            int r=0;
            for(List<String> row:table.rows){
                if(Thread.currentThread().isInterrupted()||row.size()!=table.columns)throw new IOException("Workbook save canceled.");
                grid.append("<row r=\"").append(++r).append("\">");
                for(int i=0;i<row.size();i++){
                    String value=row.get(i);
                    if(value.isEmpty())continue; // Rectangular dimensions retain the empty cells.
                    grid.append("<c r=\"").append((char)('A'+i)).append(r)
                            .append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">");
                    escape(value,grid);grid.append("</t></is></c>");
                    if(grid.length()>1_000_000)throw new IOException("Workbook text exceeds the export limit.");
                }
                grid.append("</row>");
            }
            part(zip,"xl/worksheets/sheet1.xml",grid.append("</sheetData></worksheet>").toString());
        }
        if(out.size()>MAX_BYTES)throw new IOException("Workbook exceeds the export limit.");
        return out.toByteArray();
    }

    private static String relationships(String type,String target){
        return "<Relationships xmlns=\""+PKG+"\"><Relationship Id=\"rId1\" Type=\""+REL+"/"+type
                +"\" Target=\""+target+"\"/></Relationships>";
    }
    private static void part(ZipOutputStream zip,String path,String xml)throws IOException{
        ZipEntry entry=new ZipEntry(path);entry.setTime(0);zip.putNextEntry(entry);
        zip.write(XML.getBytes(StandardCharsets.UTF_8));zip.write(xml.getBytes(StandardCharsets.UTF_8));zip.closeEntry();
    }
    private static void escape(String value,StringBuilder out)throws IOException{
        for(int i=0;i<value.length();){
            int ch=value.codePointAt(i);
            if(ch==0xD)out.append("&#13;");
            else if(ch==0x9||ch==0xA||ch>=0x20&&ch<=0xD7FF||ch>=0xE000&&ch<=0xFFFD||ch>=0x10000&&ch<=0x10FFFF){
                if(ch=='&')out.append("&amp;");
                else if(ch=='<')out.append("&lt;");
                else if(ch=='>')out.append("&gt;");
                else if(ch=='_'&&unicodeEscape(value,i))out.append("_x005F_");
                else out.appendCodePoint(ch);
            }else throw new IOException("Workbook contains invalid text encoding.");
            i+=Character.charCount(ch);
        }
    }
    private static boolean unicodeEscape(String value,int at){
        if(at+6>=value.length()||(value.charAt(at+1)!='x'&&value.charAt(at+1)!='X')||value.charAt(at+6)!='_')return false;
        for(int i=at+2;i<at+6;i++){
            char c=value.charAt(i);
            if(!((c>='0'&&c<='9')||(c>='a'&&c<='f')||(c>='A'&&c<='F')))return false;
        }
        return true;
    }
}
