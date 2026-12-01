package com.thekain.runtime.lab;

import android.content.Context;
import android.os.*;
import org.json.JSONObject;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.zip.*;

/** Inventory comes from this installed APK; bytes come from assets, never a mutable Python cache. */
final class IsolatedResources {
    private static final char[] HEX_DIGITS="0123456789abcdef".toCharArray();
    private static final int MAX_ASSET_BYTES = 32 * 1024 * 1024;
    private static final int ASSET_CHUNK_BYTES = 16 * 1024;
    static String hex(byte[] data) {
        // Called for every verified asset before the operation deadline. Avoid
        // allocating a Formatter and format parser for each digest byte.
        char[] out=new char[data.length*2];
        for(int i=0;i<data.length;i++) {int value=data[i]&255;out[i*2]=HEX_DIGITS[value>>>4];out[i*2+1]=HEX_DIGITS[value&15];}
        return new String(out);
    }
    static byte[] bytes(InputStream in,int max) throws Exception {
        ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[16384];int n;
        while((n=in.read(b))!=-1) {if(out.size()+n>max)throw new IOException("RESOURCE_LIMIT");out.write(b,0,n);}return out.toByteArray();
    }
    private static ParcelFileDescriptor snapshot(Context context,byte[] data) throws Exception {
        File file=File.createTempFile("isolated-fixture-",".tmp",context.getCacheDir());
        ParcelFileDescriptor fd=null;
        try {
            try(FileOutputStream out=new FileOutputStream(file)) {out.write(data);}
            fd=ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY);
            if(!file.delete())throw new IOException("RESOURCE_UNLINK");return fd;
        }catch(Exception e) {if(fd!=null)fd.close();throw e;}
        finally {if(file.exists())file.delete();}
    }
    static IsolatedInput prepare(Context context,RuntimeRequest request,int mode,File fixtureHome,IsolatedLease.Guard guard) throws Exception {
        return prepare(context,request,mode,fixtureHome,guard,()->false);
    }
    private static void check(RuntimeRequest request,BooleanSupplier stop) throws IOException {
        if(stop.getAsBoolean() || Thread.currentThread().isInterrupted())throw new IOException("RESOURCE_RETIRED");
        if(SystemClock.elapsedRealtime()>=request.deadline)throw new IOException("RESOURCE_DEADLINE");
    }
    static byte[] readAsset(InputStream in, int length, RuntimeRequest request, BooleanSupplier stop) throws IOException {
        if (length < 0 || length > MAX_ASSET_BYTES) throw new IOException("RESOURCE_BUDGET");
        check(request, stop);
        byte[] raw = new byte[length];
        int offset = 0;
        while (offset < raw.length) {
            check(request, stop);
            int count = in.read(raw, offset, Math.min(ASSET_CHUNK_BYTES, raw.length - offset));
            if (count < 1) throw new IOException("RESOURCE_HASH");
            offset += count;
        }
        check(request, stop);
        if (in.read() != -1) throw new IOException("RESOURCE_LIMIT");
        return raw;
    }
    static IsolatedInput prepare(Context context,RuntimeRequest request,int mode,File fixtureHome,IsolatedLease.Guard guard,BooleanSupplier stop) throws Exception {
        return prepare(context,request,mode,fixtureHome,guard,stop,stage -> {});
    }
    static IsolatedInput prepare(Context context,RuntimeRequest request,int mode,File fixtureHome,IsolatedLease.Guard guard,
            BooleanSupplier stop,Consumer<IsolatedRuntime.SourceStage> phase) throws Exception {
        if(Looper.myLooper()==Looper.getMainLooper())throw new IOException("BACKGROUND_REQUIRED");
        String abi=Build.SUPPORTED_ABIS[0];
        if(!abi.equals("x86_64") && !abi.equals("arm64-v8a"))throw new IOException("ABI");
        JSONObject inventory;
        try(InputStream in=context.getAssets().open("inventory-"+abi+".json")) {
            inventory=new JSONObject(new String(bytes(in,2*1024*1024),java.nio.charset.StandardCharsets.UTF_8));
        }
        phase.accept(IsolatedRuntime.SourceStage.RESOURCE_INVENTORY_READ);
        File zip=File.createTempFile("isolated-python-",".zip",context.getCacheDir());
        ParcelFileDescriptor resources=null,certificate=null,key=null;
        try {
            long total=0;Set<String> names=new HashSet<>();List<String> entries=new ArrayList<>();
            for(Iterator<String> it=inventory.keys();it.hasNext();)entries.add(it.next());Collections.sort(entries);
            // ZIP header fields generate many single-byte writes at this layer.
            try (ZipOutputStream out = new ZipOutputStream(
                    new BufferedOutputStream(new FileOutputStream(zip), 64 * 1024))) {
                MessageDigest assetHash = MessageDigest.getInstance("SHA-256");
                CRC32 crc = new CRC32();
                for(String entry:entries) {
                    check(request,stop);
                    String std="lib/python3.14/",site=std+"site-packages/";
                    if(!entry.startsWith(std) || entry.contains("..") || entry.contains("\\"))throw new IOException("RESOURCE_PATH");
                    String name=entry.startsWith(site)?entry.substring(site.length()):entry.substring(std.length());
                    if(name.isEmpty() || name.startsWith("/") || !names.add(name))throw new IOException("RESOURCE_COLLISION");
                    JSONObject expected=inventory.getJSONObject(entry);long length=expected.getLong("bytes");total+=length;
                    if(length<0 || length>MAX_ASSET_BYTES || total>150L*1024*1024)throw new IOException("RESOURCE_BUDGET");
                    byte[] raw;
                    try (InputStream in = context.getAssets().open("runtime/" + abi + "/" + entry)) {
                        raw = readAsset(in, (int) length, request, stop);
                    }
                    check(request,stop);
                    if (!hex(assetHash.digest(raw)).equals(expected.getString("sha256")))
                        throw new IOException("RESOURCE_HASH");
                    crc.reset();
                    crc.update(raw);
                    ZipEntry zipEntry = new ZipEntry(name);
                    zipEntry.setMethod(ZipEntry.STORED);
                    zipEntry.setSize(raw.length);
                    zipEntry.setCompressedSize(raw.length);
                    zipEntry.setCrc(crc.getValue());
                    zipEntry.setTime(0);
                    out.putNextEntry(zipEntry);
                    for (int offset = 0; offset < raw.length; offset += ASSET_CHUNK_BYTES) {
                        check(request, stop);
                        out.write(raw, offset, Math.min(ASSET_CHUNK_BYTES, raw.length - offset));
                    }
                    out.closeEntry();
                }
                phase.accept(IsolatedRuntime.SourceStage.RESOURCE_ZIP_ENTRIES_WRITTEN);
            }
            phase.accept(IsolatedRuntime.SourceStage.RESOURCE_ZIP_FINALIZED);
            long size=zip.length();if(size<=0 || size>160L*1024*1024)throw new IOException("ZIP_LIMIT");
            MessageDigest hash=MessageDigest.getInstance("SHA-256");
            try(InputStream in=new FileInputStream(zip)) {byte[] b=new byte[16384];int n;while((n=in.read(b))!=-1) {check(request,stop);hash.update(b,0,n);}}
            String digest=hex(hash.digest());
            phase.accept(IsolatedRuntime.SourceStage.RESOURCE_ZIP_DIGEST_READY);
            resources=ParcelFileDescriptor.open(zip,ParcelFileDescriptor.MODE_READ_ONLY);
            // These are public, ephemeral owned TLS-fixture credentials, never release signing material.
            if(request.operation==RuntimeRequest.SOURCE_ANALYZE) {
                // No TLS fixture credentials or mutable Python installation are needed in the product path.
                // Fixed nonempty sealed sentinels retain the existing exec-FD layout; memory TLS probing is not requested.
                certificate=snapshot(context,new byte[]{0});key=snapshot(context,new byte[]{0});
            }else {
                File home=fixtureHome==null?RuntimeAssets.prepare(context):fixtureHome;
                try(InputStream in=new FileInputStream(new File(home,"fixtures/owned-ca.pem"))) {certificate=snapshot(context,bytes(in,16384));}
                try(InputStream in=new FileInputStream(new File(home,"fixtures/owned-key.pem"))) {key=snapshot(context,bytes(in,16384));}
            }
            if(mode==IsolatedInput.BAD_DIGEST)digest="0000000000000000000000000000000000000000000000000000000000000000";
            if(!zip.delete())throw new IOException("RESOURCE_UNLINK");
            return new IsolatedInput(request,mode,resources,certificate,key,size,digest,context.getFileStreamPath("isolated-owner-canary").getAbsolutePath(),guard);
        }catch(Exception e) {
            for(ParcelFileDescriptor fd:new ParcelFileDescriptor[]{resources,certificate,key})if(fd!=null)fd.close();throw e;
        }finally {if(zip.exists())zip.delete();}
    }
    private IsolatedResources() { }
}
