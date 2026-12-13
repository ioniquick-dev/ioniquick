package com.ioniqquick

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import kotlinx.coroutines.*
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** Run only on an emulator: deliberately enables DEMO and never uses an account. */
class SmokeInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val results=Bundle()
        try {
            check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk")) { "Emulator required" }
            runBlocking(Dispatchers.IO) {
                val g=targetContext.graph
                g.ready.await()
                g.signIn("","",true)
                check(g.state.value.demo && g.state.value.snapshot?.tractionReported==true) { "Demo snapshot failed" }
                g.update { it.copy(climate=Climate(23.5,1,true,true),departures=emptyList(),minimumBattery=20,checkAux=false,paused=false) }
                g.command("start")
                check(g.state.value.snapshot?.airCtrlOn==true) { "Demo start failed" }
                g.command("stop")
                check(g.state.value.snapshot?.airCtrlOn==false) { "Demo stop failed" }
                g.targets(70,80)
                check(g.state.value.snapshot?.evStatus?.acChargeTarget==70) { "Demo charge target failed" }
                val reopened=QuickGraph(targetContext)
                reopened.ready.await()
                check(reopened.state.value.climate==Climate(23.5,1,true,true)) { "Encrypted settings restore failed" }
                reopened.scope.cancel()
                check(Departures.allowed(targetContext)) { "Alarm permission required" }
                val ready=Instant.now().truncatedTo(ChronoUnit.MINUTES).plus(Policy.CLIMATE_MINUTES+3L,ChronoUnit.MINUTES) /* climate run + 2-minute check lead + 1 to spare */.atZone(ZoneId.systemDefault())
                val d=Departure(name="Emulator integration test",date=ready.toLocalDate().toString(),minute=ready.hour*60+ready.minute,
                    climate=Climate(23.0,1),vehicleVin=g.state.value.selected)
                val since=System.currentTimeMillis() // Earlier runs leave their own results in the log.
                g.saveDeparture(d)
                sendStatus(1,Bundle().apply {putString("stage","Waiting for real AlarmManager departure in demo mode")})
                withTimeout(230_000) {
                    while(g.state.value.events.none { it.at>=since && it.text=="Scheduled climate is on" }) {
                        delay(1000)
                        val fail=g.state.value.events.firstOrNull { it.at>System.currentTimeMillis()-1000 && (it.text.startsWith("Skipped:") || it.text.startsWith("Departure interrupted")) }
                        check(fail==null) {fail?.text.orEmpty()}
                    }
                }
                check(g.state.value.departures.first {it.id==d.id}.lastClaim>0) { "Occurrence not claimed" }
                check(Policy.next(g.state.value.departures.first {it.id==d.id},System.currentTimeMillis())==null) {"Duplicate occurrence eligible"}
                check(Policy.underway(g.state.value.departures.first {it.id==d.id},System.currentTimeMillis())?.readyAt==ready.toInstant().toEpochMilli()) {"Claimed departure not shown as under way"}
                check(g.state.value.events.count {it.at>=since && it.text=="Scheduled climate is on"}==1) {"Duplicate start"}
                g.command("stop")
                g.removeDeparture(d.id)
                val soon=Instant.now().truncatedTo(ChronoUnit.MINUTES).plus(2,ChronoUnit.MINUTES).atZone(ZoneId.systemDefault())
                val checkSince=System.currentTimeMillis()
                g.update { it.copy(contactCheck=true,contactCheckMinute=soon.hour*60+soon.minute,contactClaimedAt=0,contactRetryAt=0,answeredAtByVin=emptyMap()) }
                Departures.reschedule(targetContext,g.state.value)
                sendStatus(1,Bundle().apply {putString("stage","Waiting for the daily connection check's alarm")})
                withTimeout(180_000) {
                    while(g.state.value.events.none { it.at>=checkSince && it.text=="Daily check: the car answered" }) delay(1000)
                }
                check(g.state.value.answeredAtByVin.isNotEmpty() && g.state.value.contactRetryAt==0L) { "Daily check not recorded" }
                // Left showing, so its wording can be checked on screen.
                ContactCheck.notify(targetContext,g.state.value.selected,contactText(g.state.value,g.state.value.selected,System.currentTimeMillis()))
                g.update { it.copy(contactCheck=null) }
                Departures.reschedule(targetContext,g.state.value)
                results.putString("result","PASS: demo start/stop, charge limits, encrypted restore, actual alarm/service departure, duplicate prevention, daily connection check")
            }
            finish(Activity.RESULT_OK,results)
        } catch (e:Throwable) {
            results.putString("result","FAIL: ${e.javaClass.simpleName}: ${e.message}")
            finish(Activity.RESULT_CANCELED,results)
        }
    }
}
