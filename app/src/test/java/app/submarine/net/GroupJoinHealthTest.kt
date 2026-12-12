package app.submarine.net

import org.junit.Assert.*
import org.junit.Test

class GroupJoinHealthTest {
    private val hosted="https://submarine.pythonanywhere.com"
    private val placeholder="<h1>Coming Soon!</h1><p>This is going to be another great website hosted by <a>PythonAnywhere</a>.</p>"

    @Test fun recognizesCompatibleReceiver() {
        val result=groupJoinHealthResponse(hosted,200,"application/json",
            """{"service":"submarine-group-join","version":1}""")
        assertEquals("1",result["version"].toString())
    }

    @Test fun recognizesHostingPlaceholderWithEitherRegionAndHttpStatus() {
        val us=assertThrows(GroupJoinHealthError::class.java) {
            groupJoinHealthResponse(hosted,200,"text/html; charset=utf-8",placeholder)
        }
        val eu=assertThrows(GroupJoinHealthError::class.java) {
            groupJoinHealthResponse("https://submarine.eu.pythonanywhere.com",404,"text/html",placeholder)
        }
        assertEquals("https://www.pythonanywhere.com/web_app_setup/",us.hostingPanel)
        assertEquals("https://eu.pythonanywhere.com/web_app_setup/",eu.hostingPanel)
    }

    @Test fun genericFailuresDoNotPromptRenewal() {
        val cases=listOf(
            Triple(hosted,503,"<h1>Something went wrong</h1>"),
            Triple(hosted,200,"<h1>Coming Soon!</h1>"),
            Triple(hosted,200,"""{"service":"submarine-group-join","version":2}"""),
            Triple("https://invites.example.org",404,placeholder),
            Triple("https://submarine.pythonanywhere.com.example.org",200,placeholder),
        )
        for((origin,code,body) in cases) {
            val error=assertThrows(GroupJoinHealthError::class.java) {
                groupJoinHealthResponse(origin,code,"text/html",body)
            }
            assertNull(error.hostingPanel)
        }
    }
}
