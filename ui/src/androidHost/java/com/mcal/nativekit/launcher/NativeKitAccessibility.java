package com.mcal.nativekit.launcher;

import android.graphics.Rect;
import android.os.Bundle;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;

/** SDK virtual accessibility nodes for the Native canvas. All methods run on the host UI thread. */
public final class NativeKitAccessibility extends View.AccessibilityDelegate implements AutoCloseable {
    public interface Listener {
        boolean onAction(String key, String action, String text, int anchor, int caret, float value);
    }
    private final View view;
    private Listener listener;
    private final HashMap<String,Integer> ids = new HashMap<>();
    private final HashMap<Integer,JSONObject> nodes = new HashMap<>();
    private final ArrayList<Integer> order = new ArrayList<>();
    private int serial = 1, accessibilityFocus = View.NO_ID;
    private boolean closed;
    private final AccessibilityNodeProvider provider = new AccessibilityNodeProvider() {
        @Override public AccessibilityNodeInfo createAccessibilityNodeInfo(int id) { return node(id); }
        @Override public boolean performAction(int id, int action, Bundle arguments) { return perform(id, action, arguments); }
        @Override public AccessibilityNodeInfo findFocus(int focus) {
            if (focus == AccessibilityNodeInfo.FOCUS_ACCESSIBILITY) return node(accessibilityFocus);
            for (int id : order) if (nodes.get(id).optBoolean("focused")) return node(id);
            return null;
        }
    };
    public NativeKitAccessibility(View view, Listener listener) {
        this.view = view; this.listener = listener;
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        view.setAccessibilityDelegate(this);
    }
    @Override public AccessibilityNodeProvider getAccessibilityNodeProvider(View host) { return closed ? null : provider; }
    @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(host, info);
        for (int id : order) info.addChild(view, id);
    }
    /** Coordinates in the snapshot are SDK logical pixels; density converts to Android view pixels. */
    public void update(String snapshot, float density) {
        if (closed) return;
        try {
            JSONArray next = new JSONArray(snapshot);
            HashSet<String> keep = new HashSet<>();
            HashMap<Integer,JSONObject> replacement = new HashMap<>();
            ArrayList<Integer> replacementOrder = new ArrayList<>();
            for (int index=0; index<next.length(); index++) {
                JSONObject item=next.getJSONObject(index); String key=item.getString("key");
                if (!keep.add(key)) throw new IllegalArgumentException("Duplicate accessibility key");
                Integer id=ids.get(key); if(id==null){id=serial++;ids.put(key,id);}
                item.put("density",density);replacement.put(id,item);replacementOrder.add(id);
            }
            ids.keySet().retainAll(keep); nodes.clear();nodes.putAll(replacement);order.clear();order.addAll(replacementOrder);
            if(!nodes.containsKey(accessibilityFocus))accessibilityFocus=View.NO_ID;
            view.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
        } catch (org.json.JSONException error) { throw new IllegalArgumentException("Invalid accessibility snapshot",error); }
    }
    private AccessibilityNodeInfo node(int id) {
        if(closed)return null;
        if(id==View.NO_ID){AccessibilityNodeInfo root=AccessibilityNodeInfo.obtain(view);root.setPackageName(view.getContext().getPackageName());root.setClassName("android.view.View");for(int child:order)root.addChild(view,child);return root;}
        JSONObject item=nodes.get(id);if(item==null)return null;
        AccessibilityNodeInfo info=AccessibilityNodeInfo.obtain();info.setSource(view,id);info.setParent(view);
        info.setPackageName(view.getContext().getPackageName());info.setClassName(className(item.optString("role")));
        info.setEnabled(item.optBoolean("enabled"));info.setFocusable(has(item,"Focus"));info.setFocused(item.optBoolean("focused"));
        info.setAccessibilityFocused(accessibilityFocus==id);info.setVisibleToUser(view.isShown());
        info.setContentDescription(item.optString("label"));info.setSelected(item.optBoolean("selected"));
        if(item.has("checked")){info.setCheckable(true);info.setChecked(item.optBoolean("checked"));}
        boolean password=item.optBoolean("password");info.setPassword(password);
        if(!password&&item.has("value"))info.setText(item.optString("value"));
        if("Text".equals(item.optString("role")))info.setText(item.optString("label"));
        info.setEditable(has(item,"SetText")&&!item.optBoolean("readOnly"));
        if(item.has("anchor")&&!password)info.setTextSelection(item.optInt("anchor"),item.optInt("caret"));
        JSONObject range=item.optJSONObject("range");if(range!=null)info.setRangeInfo(AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT,(float)range.optDouble("minimum"),(float)range.optDouble("maximum"),(float)range.optDouble("value")));
        float density=(float)item.optDouble("density",1);int[] origin=new int[2];view.getLocationOnScreen(origin);
        int x=Math.round((float)item.optDouble("x")*density),y=Math.round((float)item.optDouble("y")*density);
        Rect bounds=new Rect(x,y,x+Math.round((float)item.optDouble("width")*density),y+Math.round((float)item.optDouble("height")*density));
        info.setBoundsInParent(bounds);bounds.offset(origin[0],origin[1]);info.setBoundsInScreen(bounds);
        info.addAction(accessibilityFocus==id?AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS:AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS);
        if(has(item,"Focus"))info.addAction(AccessibilityNodeInfo.ACTION_FOCUS);
        if(has(item,"Activate")){info.setClickable(true);info.addAction(AccessibilityNodeInfo.ACTION_CLICK);}
        if(has(item,"SetText"))info.addAction(AccessibilityNodeInfo.ACTION_SET_TEXT);
        if(has(item,"SetSelection"))info.addAction(AccessibilityNodeInfo.ACTION_SET_SELECTION);
        if(has(item,"ScrollForward")||has(item,"Increment"))info.addAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
        if(has(item,"ScrollBackward")||has(item,"Decrement"))info.addAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
        if(android.os.Build.VERSION.SDK_INT>=24&&has(item,"SetValue"))info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS);
        return info;
    }
    private boolean perform(int id,int action,Bundle arguments) {
        JSONObject item=nodes.get(id);if(closed||listener==null||item==null||!item.optBoolean("enabled"))return false;
        if(action==AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS||action==AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS){
            accessibilityFocus=action==AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS?id:View.NO_ID;
            event(id,action==AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS?AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED:AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED);return true;
        }
        String name=null,text=null;int anchor=-1,caret=-1;float value=Float.NaN;
        if(action==AccessibilityNodeInfo.ACTION_FOCUS)name="Focus";
        else if(action==AccessibilityNodeInfo.ACTION_CLICK)name="Activate";
        else if(action==AccessibilityNodeInfo.ACTION_SET_TEXT){name="SetText";CharSequence raw=arguments==null?null:arguments.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE);text=raw==null?"":raw.toString();}
        else if(action==AccessibilityNodeInfo.ACTION_SET_SELECTION){name="SetSelection";if(arguments==null)return false;anchor=arguments.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT,-1);caret=arguments.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,-1);}
        else if(action==AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)name=has(item,"Increment")?"Increment":"ScrollForward";
        else if(action==AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)name=has(item,"Decrement")?"Decrement":"ScrollBackward";
        else if(android.os.Build.VERSION.SDK_INT>=24&&action==AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.getId()){name="SetValue";if(arguments==null)return false;value=arguments.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE,Float.NaN);}
        return name!=null&&has(item,name)&&listener.onAction(item.optString("key"),name,text,anchor,caret,value);
    }
    private void event(int id,int type){AccessibilityEvent event=AccessibilityEvent.obtain(type);event.setSource(view,id);event.setPackageName(view.getContext().getPackageName());if(view.getParent()!=null)view.getParent().requestSendAccessibilityEvent(view,event);}
    private static boolean has(JSONObject node,String action){JSONArray actions=node.optJSONArray("actions");if(actions!=null)for(int i=0;i<actions.length();i++)if(action.equals(actions.optString(i)))return true;return false;}
    private static String className(String role){switch(role){case "TextField":return "android.widget.EditText";case "Button":return "android.widget.Button";case "Switch":return "android.widget.Switch";case "Checkbox":return "android.widget.CheckBox";case "RadioButton":return "android.widget.RadioButton";case "Slider":return "android.widget.SeekBar";case "Image":return "android.widget.ImageView";case "ScrollView":return "android.widget.ScrollView";default:return "android.view.View";}}
    @Override public void close(){if(closed)return;closed=true;listener=null;nodes.clear();ids.clear();order.clear();view.setAccessibilityDelegate(null);}
}
