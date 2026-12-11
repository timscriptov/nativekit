package com.mcal.storage;

import android.content.Context;
import android.content.ContextWrapper;
import android.test.AndroidTestCase;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.Arrays;

/** Explicit Android instrumented source gate; requires the SDK Java helper and real Keystore. */
public final class NativeKitSecretsDeviceTest extends AndroidTestCase {
    public void testRealKeystoreBinaryEmptyTamperingAndMissingKey() throws Exception {
        String app="com.nativekit.storage.test.x"+Long.toHexString(System.nanoTime());String name="owned-fixture";
        NativeKitSecrets vault=new NativeKitSecrets(getContext());
        KeyStore keys=KeyStore.getInstance("AndroidKeyStore");keys.load(null);
        File directory=new File(new File(getContext().getNoBackupFilesDir(),"nativekit-secrets"),app);
        try {
            vault.put(app,name,new byte[]{0,-1,42});assertEquals(0,vault.errorCode());assertTrue(Arrays.equals(new byte[]{0,-1,42},vault.get(app,name)));assertEquals(0,vault.errorCode());
            vault.put(app,name,new byte[0]);assertEquals(0,vault.errorCode());assertEquals(0,vault.get(app,name).length);
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(name.getBytes(StandardCharsets.UTF_8));StringBuilder hex=new StringBuilder();for(byte value:digest)hex.append(String.format(java.util.Locale.ROOT,"%02x",value&255));
            try(FileOutputStream file=new FileOutputStream(new File(directory,hex.toString()))){file.write(new byte[]{1,2,3});}
            assertNull(vault.get(app,name));assertEquals(6,vault.errorCode());
            vault.put(app,name,new byte[]{7});assertEquals(0,vault.errorCode());keys.deleteEntry("nativekit.storage/v1/"+app);
            assertNull(vault.get(app,name));assertEquals(4,vault.errorCode());
            assertTrue(vault.remove(app,name));assertEquals(0,vault.errorCode());
        } finally {
            keys.deleteEntry("nativekit.storage/v1/"+app);
            File[] files=directory.listFiles();if(files!=null)for(File file:files)file.delete();directory.delete();
            // Never remove the shared namespace.lock: other app processes may still hold it.
        }
    }
    public void testPermissionFailureIsExplicitAndNeverFallsBack() {
        Context denied=new ContextWrapper(getContext()) {
            @Override public Context getApplicationContext(){return this;}
            @Override public File getNoBackupFilesDir(){throw new SecurityException("fixture");}
        };
        NativeKitSecrets vault=new NativeKitSecrets(denied);vault.put("com.nativekit.denied","key",new byte[]{42});assertEquals(5,vault.errorCode());assertNull(vault.get("com.nativekit.denied","key"));assertEquals(5,vault.errorCode());
    }
}
