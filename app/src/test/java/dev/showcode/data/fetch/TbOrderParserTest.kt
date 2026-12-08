package dev.showcode.data.fetch

import dev.showcode.core.account.FailureKind
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 订单响应的两种 schema；mtop 主源和 WebView 第二源共用同一解析。 */
class TbOrderParserTest {

    @Test
    fun `已有有效令牌时只请求一次订单`() {
        val original = "cookie2=valid; unb=1; _m_h5_tk=saved_123"
        var requests = 0
        TbFetcher.requestWithMtopToken(original, refresh = { error("不应预先刷新令牌") }) { cookie, token ->
            requests++
            assertEquals(original, cookie)
            assertEquals("saved", token)
            """{"ret":["SUCCESS::调用成功"]}""" to cookie
        }
        assertEquals(1, requests)
    }

    @Test
    fun `平台拒绝旧令牌后使用响应里的新令牌重试一次`() {
        val original = "cookie2=valid; unb=1; _m_h5_tk=old_123"
        val renewed = "cookie2=valid; unb=1; _m_h5_tk=new_456"
        val tokens = mutableListOf<String>()
        TbFetcher.requestWithMtopToken(original, refresh = { error("响应已提供新值") }) { _, token ->
            tokens += token
            """{"ret":["FAIL_SYS_TOKEN_EXPIRED::过期"]}""" to renewed
        }
        assertEquals(listOf("old", "new"), tokens)
    }

    @Test
    fun `登录会话过期和订单接口令牌过期分开处理`() {
        fun kindFor(code: String): FailureKind {
            val response = "callback(${JSONObject().put("ret", JSONArray().put("$code::错误"))})"
            return assertThrows(FetchFailure::class.java) {
                TbFetcher.parseOrderResponse(response)
            }.kind
        }
        assertEquals(FailureKind.AUTH, kindFor("FAIL_SYS_SESSION_EXPIRED"))
        assertEquals(FailureKind.TRANSIENT, kindFor("FAIL_SYS_TOKEN_EXPIRED"))
        assertEquals(FailureKind.TRANSIENT, kindFor("FAIL_SYS_TOKEN_EMPTY"))
    }

    @Test
    fun `mainOrders schema parses order and goods`() {
        val inner = JSONObject()
            .put("mainOrders", JSONArray().put(
                JSONObject()
                    .put("id", "000000000000000001")
                    .put("statusInfo", JSONObject().put("text", "运输中"))
                    .put("subOrders", JSONArray().put(
                        JSONObject().put("itemInfo", JSONObject().put("title", "明日方舟 山山兔")),
                    )),
            ))
        val body = JSONObject().put("data", JSONObject().put("result", inner.toString())).toString()
        val page = TbFetcher.parseOrderResponse(body)
        assertEquals(1, page.orders.size)
        assertEquals("000000000000000001", page.orders[0].id)
        assertEquals("运输中", page.orders[0].status)
        assertEquals("明日方舟 山山兔", page.orders[0].goods?.title)
    }

    @Test
    fun `Main_ key schema parses legacy field layout`() {
        val inner = JSONObject().put(
            "Main_1",
            JSONObject().put(
                "fields",
                JSONObject().put("orderId", "261109-13507758").put("orderStatus", "已揽件"),
            ),
        )
        val body = JSONObject().put("data", JSONObject().put("result", inner.toString())).toString()
        val page = TbFetcher.parseOrderResponse(body)
        assertEquals(1, page.orders.size)
        assertEquals("261109-13507758", page.orders[0].id)
        assertEquals("已揽件", page.orders[0].status)
    }

    @Test
    fun `empty mainOrders is a valid empty page`() {
        val inner = JSONObject().put("mainOrders", JSONArray())
        val body = JSONObject().put("data", JSONObject().put("result", inner.toString())).toString()
        val page = TbFetcher.parseOrderResponse(body)
        assertTrue(page.orders.isEmpty())
    }
}
