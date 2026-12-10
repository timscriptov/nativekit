//! Bounded OS credential-store ABI. Never selects keyring's global default/mock builder.
use std::{cell::RefCell, panic::{catch_unwind,AssertUnwindSafe}, slice, str};
use zeroize::Zeroizing;
thread_local! { static ERROR: RefCell<&'static str> = const { RefCell::new("") }; }
const LIMIT:usize=2048;
const ENVELOPE:&[u8]=b"NKSV1\0";
fn failure(code:i32,message:&'static str)->i32{ERROR.with(|e|*e.borrow_mut()=message);code}
fn guard(body:impl FnOnce()->i32)->i32{ERROR.with(|e|*e.borrow_mut()="");catch_unwind(AssertUnwindSafe(body)).unwrap_or_else(|_|failure(8,"OS secure storage operation panicked"))}
unsafe fn text<'a>(pointer:*const u8,length:usize,max:usize)->Result<&'a str,i32>{
    if pointer.is_null() || length==0 || length>max{return Err(failure(7,"Invalid secure storage identifier"));}
    let value=str::from_utf8(slice::from_raw_parts(pointer,length)).map_err(|_|failure(7,"Invalid secure storage identifier"))?;
    if value.contains('\0'){return Err(failure(7,"Invalid secure storage identifier"));}Ok(value)
}
#[cfg(any(target_os="ios",target_os="macos",target_os="windows",target_os="linux"))]
fn entry(app:&str,key:&str)->Result<keyring::Entry,i32>{
    #[cfg(target_os="ios")] let builder=keyring::ios::default_credential_builder();
    #[cfg(target_os="macos")] let builder=keyring::macos::default_credential_builder();
    #[cfg(target_os="windows")] let builder=keyring::windows::default_credential_builder();
    #[cfg(target_os="linux")] let builder=keyring::secret_service::default_credential_builder();
    builder.build(None,&format!("nativekit/{app}"),key).map(keyring::Entry::new_with_credential).map_err(map_error)
}
#[cfg(any(target_os="ios",target_os="macos",target_os="windows",target_os="linux"))]
fn map_error(error:keyring::Error)->i32{match error{
    keyring::Error::NoEntry=>1,
    keyring::Error::NoStorageAccess(_)=>failure(4,"OS vault is locked or access is denied"),
    keyring::Error::TooLong(..)|keyring::Error::Invalid(..)=>failure(7,"OS vault rejected the identifier or value size"),
    keyring::Error::Ambiguous(..)|keyring::Error::BadEncoding(..)=>failure(6,"OS vault contains an ambiguous or invalid entry"),
    _=>failure(3,"OS credential service is unavailable"),
}}
#[no_mangle] pub extern "C" fn nk_storage_secret_abi_version()->u32{1}
#[no_mangle] pub extern "C" fn nk_storage_secret_backend()->u32{
    if cfg!(target_os="ios")||cfg!(target_os="macos"){1}else if cfg!(target_os="windows"){2}else if cfg!(target_os="linux"){3}else{0}
}
/// Pointers must address disjoint live allocations for the declared lengths. Result 1 means missing.
#[no_mangle] pub unsafe extern "C" fn nk_storage_secret_get(app:*const u8,app_len:usize,key:*const u8,key_len:usize,out:*mut u8,capacity:usize,size:*mut usize)->i32{guard(||{
    if out.is_null()||size.is_null()||capacity>LIMIT{return failure(7,"Invalid secret output buffer");}*size=0;
    let app=match text(app,app_len,128){Ok(v)=>v,Err(e)=>return e};let key=match text(key,key_len,256){Ok(v)=>v,Err(e)=>return e};
    #[cfg(any(target_os="ios",target_os="macos",target_os="windows",target_os="linux"))]{
        let entry=match entry(app,key){Ok(v)=>v,Err(e)=>return e};let secret=match entry.get_secret(){Ok(v)=>Zeroizing::new(v),Err(e)=>return map_error(e)};
        if !secret.starts_with(ENVELOPE){return failure(6,"OS secret has an unknown storage format");}
        let payload=&secret[ENVELOPE.len()..];
        if payload.len()>LIMIT||payload.len()>capacity{return failure(7,"OS secret exceeds supported output limit");}
        std::ptr::copy_nonoverlapping(payload.as_ptr(),out,payload.len());*size=payload.len();0
    }
    #[cfg(not(any(target_os="ios",target_os="macos",target_os="windows",target_os="linux")))]{let _=(app,key);failure(2,"No OS vault backend for this target")}
})}
#[no_mangle] pub unsafe extern "C" fn nk_storage_secret_set(app:*const u8,app_len:usize,key:*const u8,key_len:usize,value:*const u8,length:usize)->i32{guard(||{
    if value.is_null()||length>LIMIT{return failure(7,"Secret exceeds supported limit");}
    let app=match text(app,app_len,128){Ok(v)=>v,Err(e)=>return e};let key=match text(key,key_len,256){Ok(v)=>v,Err(e)=>return e};let mut stored=Zeroizing::new(Vec::with_capacity(ENVELOPE.len()+length));stored.extend_from_slice(ENVELOPE);stored.extend_from_slice(slice::from_raw_parts(value,length));let value=stored;
    #[cfg(any(target_os="ios",target_os="macos",target_os="windows",target_os="linux"))]{match entry(app,key).and_then(|e|e.set_secret(&value).map_err(map_error)){Ok(())=>0,Err(e)=>e}}
    #[cfg(not(any(target_os="ios",target_os="macos",target_os="windows",target_os="linux")))]{let _=(app,key,value);failure(2,"No OS vault backend for this target")}
})}
#[no_mangle] pub unsafe extern "C" fn nk_storage_secret_delete(app:*const u8,app_len:usize,key:*const u8,key_len:usize)->i32{guard(||{
    let app=match text(app,app_len,128){Ok(v)=>v,Err(e)=>return e};let key=match text(key,key_len,256){Ok(v)=>v,Err(e)=>return e};
    #[cfg(any(target_os="ios",target_os="macos",target_os="windows",target_os="linux"))]{match entry(app,key).and_then(|e|e.delete_credential().map_err(map_error)){Ok(())=>0,Err(e)=>e}}
    #[cfg(not(any(target_os="ios",target_os="macos",target_os="windows",target_os="linux")))]{let _=(app,key);failure(2,"No OS vault backend for this target")}
})}
#[no_mangle] pub unsafe extern "C" fn nk_storage_secret_copy_error(out:*mut u8,capacity:usize)->usize{
    catch_unwind(AssertUnwindSafe(||{if out.is_null()||capacity>4096{return 0;}ERROR.with(|e|{let value=e.borrow();let size=value.len().min(capacity);std::ptr::copy_nonoverlapping(value.as_ptr(),out,size);size})})).unwrap_or(0)
}
#[cfg(test)] mod tests{
    use super::*;
    #[cfg(any(target_os="ios",target_os="macos",target_os="windows",target_os="linux"))]
    #[test]
    #[ignore = "requires unlocked OS credential vault and explicit operator execution"]
    fn real_vault_round_trip_is_binary_and_cleanup_is_owned() {
        let nonce=std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos();
        let app=format!("com.nativekit.storage.test.x{}x{}",std::process::id(),nonce);let key="owned-fixture";
        let credential=entry(&app,key).expect("OS vault must be available for this explicit gate");
        struct Cleanup(keyring::Entry);impl Drop for Cleanup { fn drop(&mut self){let _=self.0.delete_credential();} }
        let owned=Cleanup(credential);
        unsafe {
            let binary=[0,255,42];let mut bytes=[0u8;LIMIT];let mut size=0;
            assert_eq!(nk_storage_secret_set(app.as_ptr(),app.len(),key.as_ptr(),key.len(),binary.as_ptr(),binary.len()),0);
            assert_eq!(nk_storage_secret_get(app.as_ptr(),app.len(),key.as_ptr(),key.len(),bytes.as_mut_ptr(),LIMIT,&mut size),0);assert_eq!(&bytes[..size],&binary);
            assert_eq!(nk_storage_secret_set(app.as_ptr(),app.len(),key.as_ptr(),key.len(),binary.as_ptr(),0),0);
            assert_eq!(nk_storage_secret_get(app.as_ptr(),app.len(),key.as_ptr(),key.len(),bytes.as_mut_ptr(),LIMIT,&mut size),0);assert_eq!(size,0);
            assert_eq!(nk_storage_secret_delete(app.as_ptr(),app.len(),key.as_ptr(),key.len()),0);
            assert_eq!(nk_storage_secret_get(app.as_ptr(),app.len(),key.as_ptr(),key.len(),bytes.as_mut_ptr(),LIMIT,&mut size),1);
        }
        drop(owned);
    }
    #[test] fn rejects_limits_before_os_access(){unsafe{let mut size=123;let mut out=[0u8;1];assert_eq!(nk_storage_secret_get(std::ptr::null(),129,std::ptr::null(),0,out.as_mut_ptr(),1,&mut size),7);assert_eq!(size,0);}}
    #[test] fn caught_panics_do_not_cross_abi(){assert_eq!(guard(||panic!("fixture")),8);}
    #[test] fn diagnostics_never_include_secret_input(){unsafe{let app=b"fixture";let key=b"fixture";let bytes=[42u8;2049];assert_eq!(nk_storage_secret_set(app.as_ptr(),app.len(),key.as_ptr(),key.len(),bytes.as_ptr(),bytes.len()),7);let mut out=[0u8;128];let count=nk_storage_secret_copy_error(out.as_mut_ptr(),out.len());assert_eq!(&out[..count],b"Secret exceeds supported limit");}}
}
