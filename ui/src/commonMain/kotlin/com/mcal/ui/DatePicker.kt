package com.mcal.ui

import com.mcal.ui.focus.focusProperties
import com.mcal.ui.input.UiKey
import com.mcal.ui.input.onKeyEvent
import com.mcal.ui.lazy.LazyListState
import com.mcal.ui.layout.*
import com.mcal.ui.geometry.Offset
import com.mcal.ui.theme.UiColors
import kotlin.math.*

public data class UiDate(public val day:Int,public val month:Int,public val year:Int){
    init{require(year in 1..9999 && month in 1..12 && day in 1..daysInMonth(month,year))}
    public fun withMonth(value:Int):UiDate=UiDate(minOf(day,daysInMonth(value,year)),value,year)
    public fun withYear(value:Int):UiDate=UiDate(minOf(day,daysInMonth(month,value)),month,value)
    public fun atMost(maximum:UiDate):UiDate=if(year*10000+month*100+day>maximum.year*10000+maximum.month*100+maximum.day)maximum else this
    public companion object {
        public fun daysInMonth(month:Int,year:Int):Int {require(month in 1..12);return when(month){2->if(year%4==0 && (year%100!=0 || year%400==0))29 else 28;4,6,9,11->30;else->31}}
        public fun fromEpochMillis(value:Long):UiDate{
            val days=value/86400000L-if(value%86400000L<0)1 else 0;val z=days+719468;val era=if(z>=0)z/146097 else (z-146096)/146097
            val doe=z-era*146097;val yoe=(doe-doe/1460+doe/36524-doe/146096)/365;var year=yoe+era*400
            val doy=doe-(365*yoe+yoe/4-yoe/100);val mp=(5*doy+2)/153;val day=doy-(153*mp+2)/5+1;val month=mp+if(mp<10)3 else -9
            year+=if(month<=2)1 else 0;return UiDate(day.toInt(),month.toInt(),year.toInt())
        }
    }
}
private class WheelPosition(var selected:Int)

/** Fixed-height, snapping wheel. Touch, mouse wheel, keyboard and mapped D-pad share one selection. */
internal fun UiScope.WheelPicker(values:List<String>,selectedIndex:Int,onSelectionChange:(Int)->Unit,modifier:Modifier=Modifier,rowHeight:Float=44f):Unit{
    require(values.isNotEmpty() && selectedIndex in values.indices && rowHeight>=36f)
    val position=remember {WheelPosition(selectedIndex)}
    val state=remember {LazyListState(selectedIndex)}
    if(position.selected!=selectedIndex){position.selected=selectedIndex;state.scrollToItem(selectedIndex)}
    fun select(index:Int){val next=index.coerceIn(values.indices);state.wheelRemainder=0f;state.scrollToItem(next);if(next!=position.selected){position.selected=next;onSelectionChange(next)}}
    state.snapExtent=rowHeight
    state.positionChanged={first,offset->val next=(first+if(offset>=rowHeight/2)1 else 0).coerceIn(values.indices);if(next!=position.selected){position.selected=next;onSelectionChange(next)}}
    Box(modifier.height(rowHeight*5).clipToBounds().clickable{}.onKeyEvent{event->when(event.key){UiKey.Up->{select(position.selected-1);true};UiKey.Down->{select(position.selected+1);true};UiKey.Home->{select(0);true};UiKey.End->{select(values.lastIndex);true};else->false}}){
        LazyColumn(Modifier.fillMaxSize(),state=state,gap=0f){
            items(values.size+4,key={it}){index->val valueIndex=index-2
                if(valueIndex !in values.indices)Spacer(Modifier.fillMaxWidth().height(rowHeight))
                else TextButton({select(valueIndex)},Modifier.fillMaxWidth().height(rowHeight).focusProperties{canFocus=false},contentPadding=PaddingValues()){
                    Text(values[valueIndex],Modifier.fillMaxWidth().centered(),style=if(valueIndex==selectedIndex)theme.typography.title.copy(size=theme.typography.title.size*1.1f,lineHeight=theme.typography.title.lineHeight*1.1f)else theme.typography.body,
                        color=if(valueIndex==selectedIndex)theme.colors.onSurface else UiColors.blend(theme.colors.onSurface,theme.colors.surface,if(abs(valueIndex-selectedIndex)==1).35f else .7f),maxLines=1)
                }
            }
        }
        Canvas(Modifier.fillMaxSize()) {drawLine(theme.colors.primary,Offset(0f,rowHeight*2),Offset(size.width,rowHeight*2),1.5f,.8f);drawLine(theme.colors.primary,Offset(0f,rowHeight*3),Offset(size.width,rowHeight*3),1.5f,.8f)}
    }
}

/** A complete date is selected; profile visibility belongs to the application's privacy model. */
internal fun UiScope.DatePicker(value:UiDate,onValueChange:(UiDate)->Unit,monthNames:List<String>,modifier:Modifier=Modifier,minimumYear:Int=1900,maximum:UiDate=UiDate(31,12,2100)):Unit{
    require(monthNames.size==12 && minimumYear in 1..maximum.year && value.year in minimumYear..maximum.year)
    fun change(date:UiDate){onValueChange(date.atMost(maximum))}
    Row(modifier.fillMaxWidth().height(220f),gap=8f){
        WheelPicker((1..UiDate.daysInMonth(value.month,value.year)).map{it.toString()},value.day-1,{change(value.copy(day=it+1))},Modifier.weight(.8f))
        WheelPicker(monthNames,value.month-1,{change(value.withMonth(it+1))},Modifier.weight(1.7f))
        WheelPicker((minimumYear..maximum.year).map{it.toString()},value.year-minimumYear,{change(value.withYear(minimumYear+it))},Modifier.weight())
    }
}
