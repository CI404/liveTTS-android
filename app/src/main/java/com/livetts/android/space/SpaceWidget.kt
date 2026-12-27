package com.livetts.android.space

import android.app.PendingIntent
import android.appwidget.*
import android.content.*
import android.widget.RemoteViews
import com.livetts.android.MainActivity
import com.livetts.android.R

class SpaceWidget:AppWidgetProvider() {
    override fun onUpdate(context:Context,manager:AppWidgetManager,ids:IntArray) {
        val views=RemoteViews(context.packageName,R.layout.space_widget)
        for((view,action) in listOf(R.id.plan to "PLAN",R.id.focus to "FOCUS")) {
            val intent=Intent(context,MainActivity::class.java).setAction("com.livetts.android."+action)
            views.setOnClickPendingIntent(view,PendingIntent.getActivity(context,view,intent,PendingIntent.FLAG_IMMUTABLE))
        }
        manager.updateAppWidget(ids,views)
    }
}
