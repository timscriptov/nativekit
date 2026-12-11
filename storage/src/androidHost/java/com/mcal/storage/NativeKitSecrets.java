package com.mcal.storage;

import android.content.Context;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.Arrays;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

/** SDK system bridge. Ciphertext is in no-backup app storage; key material stays in AndroidKeyStore.
 * No Activity reference, plaintext fallback, network synchronization or biometric UI is retained.
 */
public final class NativeKitSecrets {
    private final Context context;
    private final ThreadLocal<Integer> failure = new ThreadLocal<>();
    public NativeKitSecrets(Context context) { this.context = context.getApplicationContext(); }
    public int errorCode() { Integer value=failure.get(); return value==null?0:value; }
    private interface Operation<T> { T run() throws Exception; }
    private synchronized <T> T operation(String app, T fallback, Operation<T> body) {
        failure.set(0);
        try {
            if(Build.VERSION.SDK_INT<23) { failure.set(2); return fallback; }
            if(app==null || !app.matches("[A-Za-z][A-Za-z0-9._-]{0,127}"))throw new IllegalArgumentException();
            File root=new File(context.getNoBackupFilesDir(),"nativekit-secrets");
            if(!root.isDirectory()&&!root.mkdirs())throw new IOException();
            // FileLock also coordinates separate app processes; only one master key is generated.
            try(FileOutputStream file=new FileOutputStream(new File(root,"namespace.lock"),true);
                FileChannel channel=file.getChannel(); FileLock ignored=channel.lock()) { return body.run(); }
        } catch(SecurityException error) { failure.set(5); }
        catch(javax.crypto.AEADBadTagException error) { failure.set(6); }
        catch(android.security.keystore.KeyPermanentlyInvalidatedException error) { failure.set(4); }
        catch(android.security.keystore.UserNotAuthenticatedException error) { failure.set(4); }
        catch(java.security.UnrecoverableKeyException error) { failure.set(4); }
        catch(IllegalArgumentException error) { failure.set(7); }
        catch(Exception error) { failure.set(3); }
        return fallback;
    }
    private KeyStore keyStore() throws Exception { KeyStore store=KeyStore.getInstance("AndroidKeyStore");store.load(null);return store; }
    private SecretKey key(String app,boolean create) throws Exception {
        KeyStore store=keyStore();String alias="nativekit.storage/v1/"+app;
        Key existing=store.getKey(alias,null);
        if(existing!=null)return (SecretKey)existing;
        if(!create)throw new UnrecoverableKeyException();
        KeyGenerator generator=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build());
        return generator.generateKey();
    }
    private void syncDirectory(File directory) throws Exception {
        // Public Android SDK has no O_DIRECTORY. Avoid blocking on a substituted FIFO,
        // reject a final symlink, then validate the opened fd rather than rechecking its path.
        int flags=android.system.OsConstants.O_RDONLY|android.system.OsConstants.O_NONBLOCK
            |android.system.OsConstants.O_NOFOLLOW|android.system.OsConstants.O_CLOEXEC;
        java.io.FileDescriptor descriptor=android.system.Os.open(directory.getAbsolutePath(),flags,0);
        try {
            if(!android.system.OsConstants.S_ISDIR(android.system.Os.fstat(descriptor).st_mode))
                throw new IOException("Secret storage path is not a directory");
            android.system.Os.fsync(descriptor);
        } finally { android.system.Os.close(descriptor); }
    }
    private File path(String app,String key) throws Exception {
        if(key==null || key.length()>256)throw new IllegalArgumentException();
        byte[] name=key.getBytes(StandardCharsets.UTF_8);
        if(name==null || name.length<1 || name.length>256 || key.indexOf(0)>=0)throw new IllegalArgumentException();
        File directory=new File(new File(context.getNoBackupFilesDir(),"nativekit-secrets"),app);
        if(!directory.isDirectory()&&!directory.mkdirs())throw new IOException();
        byte[] digest=MessageDigest.getInstance("SHA-256").digest(name);StringBuilder hex=new StringBuilder();
        for(byte value:digest)hex.append(String.format(java.util.Locale.ROOT,"%02x",value&255));
        return new File(directory,hex.toString());
    }
    public void available(String app) { operation(app,null,()->{keyStore();return null;}); }
    public byte[] get(String app,String name) { return operation(app,null,()->{
        AtomicFile file=new AtomicFile(path(app,name)); byte[] encoded;
        try(FileInputStream input=file.openRead()) {
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();byte[] buffer=new byte[512];int count;
            while((count=input.read(buffer))!=-1) { if(bytes.size()+count>2080)throw new IllegalArgumentException();bytes.write(buffer,0,count); }
            encoded=bytes.toByteArray();
        }catch(FileNotFoundException missing){return null;}
        if(encoded.length<29 || encoded[0]!=1)throw new AEADBadTagException();
        byte[] iv=Arrays.copyOfRange(encoded,1,13);
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,key(app,false),new GCMParameterSpec(128,iv));
        cipher.updateAAD((app+"\0"+name).getBytes(StandardCharsets.UTF_8));
        byte[] plain=cipher.doFinal(encoded,13,encoded.length-13);if(plain.length>2048){Arrays.fill(plain,(byte)0);throw new IllegalArgumentException();}return plain;
    }); }
    public void put(String app,String name,byte[] value) { operation(app,null,()->{
        if(value==null || value.length>2048)throw new IllegalArgumentException();
        File destination=path(app,name);AtomicFile file=new AtomicFile(destination);Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,key(app,true));cipher.updateAAD((app+"\0"+name).getBytes(StandardCharsets.UTF_8));
        byte[] encrypted;
        try { encrypted=cipher.doFinal(value); } finally { Arrays.fill(value,(byte)0); }
        byte[] iv=cipher.getIV();if(iv.length!=12)throw new GeneralSecurityException();
        FileOutputStream output=null;
        try {
            output=file.startWrite();output.write(1);output.write(iv);output.write(encrypted);output.getFD().sync();file.finishWrite(output);output=null;
            // AtomicFile can log rename/sync errors instead of throwing. Confirm exact publication
            // and sync its namespace before returning success through the common API.
            byte[] expected=new byte[1+iv.length+encrypted.length];expected[0]=1;System.arraycopy(iv,0,expected,1,iv.length);System.arraycopy(encrypted,0,expected,1+iv.length,encrypted.length);
            try(FileInputStream input=file.openRead()) { for(byte expectedByte:expected)if(input.read()!=(expectedByte&255))throw new IOException();if(input.read()!=-1)throw new IOException(); }
            syncDirectory(destination.getParentFile());
        }
        finally { if(output!=null)file.failWrite(output);Arrays.fill(encrypted,(byte)0); }
        return null;
    }); }
    public boolean remove(String app,String name) { return operation(app,false,()->{
        File destination=path(app,name);AtomicFile file=new AtomicFile(destination);boolean found;
        try(FileInputStream ignored=file.openRead()){found=true;}catch(FileNotFoundException absent){found=false;}
        if(found){file.delete();if(destination.exists() || new File(destination.getPath()+".bak").exists() || new File(destination.getPath()+".new").exists())throw new IOException();syncDirectory(destination.getParentFile());}return found;
    }); }
}
