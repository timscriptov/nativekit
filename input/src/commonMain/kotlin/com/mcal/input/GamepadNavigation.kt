package com.mcal.input
import kotlin.math.abs
public enum class NavigationAction { Up,Down,Left,Right,Confirm,Back,PreviousTab,NextTab,ScrollUp,ScrollDown }
/** Timing, dead zones and hysteresis are shared across platform adapters and UI toolkits. */
public class GamepadNavigation(private val dispatch:(NavigationAction)->Boolean,private val scroll:(Float)->Boolean,private val release:()->Unit={}) {
 private val pressed=mutableSetOf<NavigationAction>();private var held:NavigationAction?=null;private var stick:NavigationAction?=null
 private var elapsed=0f;private var nextRepeat=.36f;private var scrollAxis=0f
 public val active:Boolean get()=held!=null || stick!=null || scrollAxis!=0f
 public fun button(action:NavigationAction,down:Boolean):Boolean {
  if(!down){if(!pressed.remove(action))return false;if(held==action){held=pressed.lastOrNull{isRepeatable(it)};elapsed=0f;nextRepeat=.36f};release();return true}
  if(!pressed.add(action))return true
  if(isRepeatable(action))held=action
  elapsed=0f;nextRepeat=.36f;return dispatch(action)
 }
 public fun leftStick(x:Float,y:Float){
  if(!x.isFinite() || !y.isFinite())return
  val magnitude=maxOf(abs(x),abs(y));val next=if(magnitude<if(stick==null).56f else .34f)null else if(abs(x)>abs(y)){if(x>0)NavigationAction.Right else NavigationAction.Left}else if(y>0)NavigationAction.Down else NavigationAction.Up
  if(next!=stick){stick=next;elapsed=0f;nextRepeat=.36f;if(next!=null)dispatch(next)}
 }
 public fun rightStick(y:Float){scrollAxis=if(y.isFinite() && abs(y)>.2f)y.coerceIn(-1f,1f)else 0f}
 public fun update(seconds:Float):Boolean {
  if(!seconds.isFinite() || seconds<=0)return false
  val dt=seconds.coerceAtMost(.1f);var changed=false
  (held ?: stick)?.let{elapsed+=dt;if(elapsed>=nextRepeat){nextRepeat=elapsed+.09f;changed=dispatch(it)}}
  if(scrollAxis!=0f)changed=scroll(scrollAxis*dt*600f) || changed
  return changed
 }
 private fun isRepeatable(action:NavigationAction):Boolean=action in setOf(NavigationAction.Up,NavigationAction.Down,NavigationAction.Left,NavigationAction.Right,NavigationAction.ScrollUp,NavigationAction.ScrollDown)
 public fun reset(){pressed.clear();held=null;stick=null;scrollAxis=0f;elapsed=0f;release()}
}
