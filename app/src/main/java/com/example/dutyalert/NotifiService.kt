package com.example.dutyalert

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URLEncoder


class NotifiService : NotificationListenerService() {
    val TAG = "NotifiService"
    private val handledMessages  = HashSet<String>()
    /**
     * 알림(StatusBarNotification)을 처리하는 함수입니다.
     *
     * 알림을 읽어서 packName이 com.kakao.talk인 것만 걸러줍니다.
     * @param sbn StatusBarNotification 객체, 수신한 알람
     */
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        sbn?:return
        val tag = "$TAG-onNotificationPosted"

        val packName = sbn.packageName
        Log.d(TAG, "packName : $packName")

        if (!isNewMessage(sbn)) Log.d(tag, "duplicated skip")
        else if (sbn.packageName == "com.kakao.talk") procMessage(sbn)
        //if(packName.contains("com.kakao.talk")) printLogSbn(sbn)
    }


    /**
     * true  → 새 메시지 (처리해도 됨)
     * false → 중복 메시지
     */
    private fun isNewMessage(sbn: StatusBarNotification): Boolean {
        val extras = sbn.notification.extras

        val text = extras
            .getCharSequence(Notification.EXTRA_TEXT)
            ?.toString()
            ?: return false

        val uniqueKey = "${sbn.postTime}_$text"

        return handledMessages.add(uniqueKey)
    }

    /**
     * StatusBarNotification 알림을 처리하고, 알림 내용에 따라 자동으로 서버 요청 및 답장을 수행합니다.
     *
     *
     * 수신한 [text]](android.text 필드)에서 첫줄 키워드를 검사해서
     *  [handleAdd], [handleDelete], [handleQuery], [handleHelp]로 분기합니다.
     *
     * 모든 서버 통신과 답장은 별도 CoroutineScope에서 처리됩니다.
     *
     * @param sbn 처리할 StatusBarNotification 객체
     */
    private fun procMessage(sbn: StatusBarNotification) {
        val tag = "$TAG-procMessage"
        val text = sbn.notification.extras.getString("android.text") ?: return
        val lines = text.split("\n")

        // dutyName + 명령어 패턴 매핑 테이블
        data class DutyCommand(
            val dutyKeyword: String,
            val commandKeyword: String,
            val handler: suspend (List<String>, StatusBarNotification) -> Unit)

        val commandsList = listOf(
            "추가" to ::handleAdd,
            "조회" to ::handleQuery,
            "삭제" to ::handleDelete,
            "" to ::handleHelp
        )
        val commands = listOf(getString(R.string.duty1), getString(R.string.duty2), getString(R.string.duty3), "중국")
            .flatMap { duty ->
            commandsList.map { (cmd, handler) ->
                DutyCommand(duty, cmd, handler)
            }
        }
        val firstLine = lines.firstOrNull() ?: return
        val matched = commands.firstOrNull { command ->
            firstLine.contains(command.dutyKeyword) && firstLine.contains(command.commandKeyword)
        }

        matched?.let{
            CoroutineScope(Dispatchers.IO).launch {
                matched.handler(lines, sbn)
            }
        }
    }


    /** 키워드 설명 보내기 함수 */
    private suspend fun handleHelp(lines: List<String>, sbn: StatusBarNotification) {
        val dutyName = determineDutyName(lines[0]) ?: return
        val ansList = mutableListOf("")
        ansList += "가능한 명령어 예시"
        ansList += "$dutyName 조회"
        ansList += "$dutyName 삭제\n2026-01-01"
        ansList += "$dutyName 추가\n2026-01-01\nㅇㅇ 홍길동, ㅅㅅ 김순자"
        sendReply(ansList, sbn)
    }

    /** dutyName 판별 함수 */
    private fun determineDutyName(line: String): String? = when {
        line.contains( getString(R.string.duty1)) -> getString(R.string.duty1full)
        line.contains(getString(R.string.duty2)) -> getString(R.string.duty2full)
        line.contains(getString(R.string.duty3)) -> getString(R.string.duty3full)
        line.contains("중국") -> getString(R.string.duty3full)
        else -> null
    }

    /** "추가" 처리 */
    private suspend fun handleAdd(lines: List<String>, sbn: StatusBarNotification) {
        if (lines.size < 3) return
        val dutyName = determineDutyName(lines[0]) ?: return
        val dept = if (lines.size > 3 && lines[3].startsWith("--")) lines[2].substring(2) else getString(R.string.default_dept_name)
        val inputParams = mapOf(
            "code" to "input",
            "dutyName" to dutyName,
            "dateString" to lines[1],
            "name" to lines[2],
            "dept" to dept
        )
        val rst = getHTTPResponse(inputParams)
        val reply = if (rst.startsWith("T")) "${dutyName}을 저장했어요 \n-------\n날짜:${lines[1]} \n대상:${lines[2]}\n부서:$dept" else rst
        sendReply(reply, sbn)
    }

    /** "조회" 처리 */
    private suspend fun handleQuery(lines: List<String>, sbn: StatusBarNotification) {
        val dutyName = determineDutyName(lines[0]) ?: return
        val inputParams = mapOf(
            "code" to "print",
            "dutyName" to dutyName
        )
        val rst = getHTTPResponse(inputParams)
            .replace(getString(R.string.default_dept_name), "\n")
            .replace("\t", " ")
        sendReply(rst, sbn)
    }

    /** "삭제" 처리 */
    private suspend fun handleDelete(lines: List<String>, sbn: StatusBarNotification) {
        if (lines.size < 2) return
        val dutyName = determineDutyName(lines[0]) ?: return
        val inputParams = mapOf(
            "code" to "delete",
            "dutyName" to dutyName,
            "dateString" to lines[1]
        )
        val rst = getHTTPResponse(inputParams)
        val reply = if (rst.startsWith("T")) "삭제 성공" else "삭제 실패"
        sendReply(reply, sbn)
    }



    /**
     * 현재 단말기의 로컬 IP 주소(IPv4)를 확인합니다.
     *
     * 내부망에 연결되어 있으면 IPv4 문자열을 반환하고,
     * 실패하거나 IP를 확인할 수 없으면 "N"을 반환합니다.
     *
     * @return IPv4 주소 문자열 또는 확인 실패 시 "N"
     */
    fun getLocalIpAddress(): String {
        val interfaces = NetworkInterface.getNetworkInterfaces()
        for (intf in interfaces) {
            val addrs = intf.inetAddresses
            for (addr in addrs) {
                if (!addr.isLoopbackAddress && addr is InetAddress) {
                    val ip = addr.hostAddress ?: return "N"
                    if (ip.indexOf(':') < 0) return ip // IPv4만 사용
                }
            }
        }
        return "N"
    }

    /**
     * 지정된 매개변수로 HTTP GET 요청을 보내고, 서버 응답을 문자열로 반환합니다.
     *
     * 내부적으로 [OkHttpClient]를 사용하며, 연결/읽기/쓰기 타임아웃을 10초로 설정합니다.
     *
     * @param params 전송할 쿼리 매개변수(Map). key-value 쌍이 URL 쿼리 문자열로 변환됨
     * @return 서버 응답 문자열. 실패 시 "실패.." 또는 "접속실패.." 반환
     */
    fun getHTTPResponse(params: Map<String, String>) : String {
        val tag = "$TAG-getHTTPResponse"
        val client = OkHttpClient.Builder()
            .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS) // 연결 시간
            .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)    // 읽기 시간
            .writeTimeout(10, java.util.concurrent.TimeUnit.SECONDS)   // 쓰기 시간
            .build()
        val query = params.entries
            .joinToString("&") {
                "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}"
            }
        val baseUrl = if(getLocalIpAddress().startsWith("192.168.")) getString(R.string.home_url) else getString(R.string.server_url)
        val url = "${baseUrl}duty/home.jsp${if (query.isNotEmpty()) "?$query" else ""}"
        Log.d(tag, url)
        val request = Request.Builder()
            .url(url)
            .build()

        client.newCall(request).execute().use { response ->
            if (response.isSuccessful) {
                val result = response.body?.string()?.trim()  // 혹시 공백 제거
                Log.d(tag,"서버 응답: $result")
                result?:return "실패.."
                return result
            } else {
                Log.d(tag,"요청 실패: ${response.code}")
                return "접속실패.."
            }
        }
    }

    /**
     * 지정된 알림(StatusBarNotification)에 대해 자동으로 답장을 전송합니다.
     *
     * 알림의 액션 버튼 중 RemoteInput이 포함된 항목을 찾아,
     * 전달된 문자열 [s]를 답장 입력값으로 전송합니다.
     *
     * @param s 전송할 답장 문자열. null이면 전송하지 않고 false 반환
     * @param sbn 답장을 보낼 대상 StatusBarNotification 객체
     * @return 답장이 성공적으로 전송되면 true, 실패하거나 조건이 맞지 않으면 false
     *
     * @throws PendingIntent.CanceledException 알림 액션 전송 중 예외 발생 가능
     */
    fun sendReply(s:String?, sbn: StatusBarNotification) : Boolean{
        s?:return false
        val tag = "$TAG-sendReply"

        val actions = sbn.notification.actions ?: return false
        Log.d(tag, "actions button: ${actions.size}")

        for(action in actions){
            val arrayOfRemoteInput = action.remoteInputs?: continue // RemoteInput = 답장입력창
            val intent = Intent()
            val bundle = Bundle()

            for(remoteInput in arrayOfRemoteInput){
                bundle.putCharSequence(remoteInput.resultKey, s)
                val s2 = if(s.length>25) s.take(10) +"..." +s.takeLast(10) else s
                Log.d(tag,  "put/ ${remoteInput.resultKey}->${s2.replace("\n"," ")} ")
            }
            RemoteInput.addResultsToIntent(action.remoteInputs, intent, bundle)
            try{
                action.actionIntent.send(this, 0, intent)
                Log.d(tag,  "send success ")
            }catch(e: PendingIntent.CanceledException){
                e.printStackTrace()
                return false
            }
        }
        return true
    }

    /**
     * 지정된 알림(StatusBarNotification)에 대해 여러 메시지를 순차적으로 전송합니다.
     *
     * 내부적으로 [sendReply(String?, StatusBarNotification)] 함수를 사용하며,
     * 각 메시지 사이에 1초 간격으로 지연을 줍니다.
     * 만약 하나라도 전송 실패하거나 지연 중 인터럽트가 발생하면 즉시 false를 반환합니다.
     *
     * @param s 전송할 답장 문자열 목록. 리스트의 각 요소가 순차적으로 전송됨
     * @param sbn 답장을 보낼 대상 StatusBarNotification 객체
     * @return 모든 메시지를 성공적으로 전송하면 true, 실패 시 false
     */
    fun sendReply(s:  MutableList<String>, sbn: StatusBarNotification) : Boolean{
        s.forEach {
            val rst = sendReply(it, sbn)
            if(!rst) return false
            try {
                Thread.sleep(1000)
            }catch(e: InterruptedException){ return false  }
        }
        return true
    }

    /**
     * 알람에 담긴 모든 정보를 읽어서 로그로 출력합니다.
     *
     * @param sbn 처리할 알람
     */
    fun printLogSbn(sbn: StatusBarNotification){
        val noty = sbn.notification
        Log.d(TAG, "sbn.notification.extras Component")
        noty.extras.keySet()?.forEach { Log.i(TAG, "[key]$it -> [value]${noty.extras[it]}") }

        val messages = noty.extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        messages?.let{
            for(m in messages){
                val msgBundle: Bundle = m as Bundle
                Log.d(TAG, "sbn.notification.extras.getParcelableArray Component")
                msgBundle.keySet().forEach {Log.i(TAG, "[key]$it -> [value]${msgBundle[it]}")}
            }
        }
    }






}