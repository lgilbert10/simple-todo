package uk.lauragilbert.todo

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate

enum class Tab(val label: String) { TODAY("Today"), DAILY("Daily"), LATER("Later"), WORK("Work") }

data class Todo(
    val id: Long,
    val text: String,
    val color: Int,
    val later: Boolean = false,
    val repeat: Boolean = false,
    val hiddenUntil: String = "",
) {
    fun visibleOn(date: String) = hiddenUntil <= date
    val tab get() = when {
        repeat -> Tab.DAILY
        later -> Tab.LATER
        else -> Tab.TODAY
    }
}

data class Stats(val total: Int = 0, val day: String = "", val today: Int = 0) {
    fun forToday(date: String) = if (day == date) this else copy(day = date, today = 0)
}

class TodoViewModel(app: Application) : AndroidViewModel(app) {
    private val file = File(app.filesDir, "todos.json")
    private val _items = MutableStateFlow(load())
    val items: StateFlow<List<Todo>> = _items.asStateFlow()

    private val statsFile = File(app.filesDir, "stats.json")
    private val _stats = MutableStateFlow(loadStats().forToday(today()))
    val stats: StateFlow<Stats> = _stats.asStateFlow()

    fun refreshDay() = _stats.update { it.forToday(today()) }

    private val prefs = app.getSharedPreferences("ea", Context.MODE_PRIVATE)
    private val workFile = File(app.filesDir, "work.json")
    private val _work = MutableStateFlow(runCatching { WorkItem.list(workFile.readText()) }.getOrDefault(emptyList()))
    val work: StateFlow<List<WorkItem>> = _work.asStateFlow()
    private val _linked = MutableStateFlow(prefs.getString("token", null) != null)
    val linked: StateFlow<Boolean> = _linked.asStateFlow()
    private val _workError = MutableStateFlow("")
    val workError: StateFlow<String> = _workError.asStateFlow()
    private val _linking = MutableStateFlow(false)
    val linking: StateFlow<Boolean> = _linking.asStateFlow()
    private val token get() = prefs.getString("token", null)

    fun link(password: String) {
        if (!Ea.configured) { _workError.value = "This build doesn't know where your EA is"; return }
        _linking.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val t = JSONObject(Ea.call("POST", "/api/work/link", null, JSONObject().put("password", password))).getString("token")
                prefs.edit().putString("token", t).apply()
                _workError.value = ""
                _linked.value = true
                loadWork()
            } catch (e: EaUnauthorized) {
                _workError.value = "Wrong password"
            } catch (e: Exception) {
                _workError.value = "Couldn't reach your EA"
            }
            _linking.value = false
        }
    }

    fun refreshWork() {
        if (token == null) return
        viewModelScope.launch(Dispatchers.IO) { loadWork() }
    }

    private fun loadWork() = ea {
        val json = Ea.call("GET", "/api/work/items", token)
        _work.value = WorkItem.list(json)
        _workError.value = ""
        val tmp = File(workFile.parentFile, "work.json.tmp")
        tmp.writeText(json)
        tmp.renameTo(workFile)
    }

    fun doneWork(item: WorkItem): Int {
        val index = _work.value.indexOf(item)
        _work.update { it - item }
        changeStats(+1)
        setWork(item, "done")
        return index
    }

    fun undoWork(item: WorkItem, index: Int) {
        if (item in _work.value) return
        changeStats(-1)
        _work.update { it.toMutableList().apply { add(index.coerceIn(0, size), item) } }
        setWork(item, "open")
    }

    private fun setWork(item: WorkItem, status: String) {
        val (cid, aid) = item.key.split(":", limit = 2)
        viewModelScope.launch(Dispatchers.IO) {
            ea { Ea.call("POST", "/api/work/items/$cid/$aid", token, JSONObject().put("status", status)) }
            loadWork()
        }
    }

    fun sendNote(text: String, sent: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = ea { Ea.call("POST", "/api/work/note", token, JSONObject().put("text", text.trim())) }
            launch(Dispatchers.Main) { sent(ok) }
            if (ok) repeat(3) { delay(30_000); loadWork() }
        }
    }

    private inline fun ea(block: () -> Unit): Boolean = try {
        block()
        true
    } catch (e: EaUnauthorized) {
        prefs.edit().remove("token").apply()
        _linked.value = false
        _workError.value = "Please link to your EA again"
        false
    } catch (e: Exception) {
        _workError.value = "Offline, showing your last list"
        false
    }

    fun add(text: String, tab: Tab) {
        val clean = text.trim().replaceFirstChar { it.uppercase() }
        if (clean.isEmpty()) return
        mutate { list ->
            val id = (list.maxOfOrNull { it.id } ?: 0L) + 1
            list + Todo(id, clean, pickColor(list), tab == Tab.LATER, tab == Tab.DAILY)
        }
    }

    fun edit(todo: Todo, text: String) {
        val clean = text.trim().replaceFirstChar { it.uppercase() }
        if (clean.isEmpty() || clean == todo.text) return
        mutate { list -> list.map { if (it.id == todo.id) it.copy(text = clean) else it } }
    }


    fun move(fromId: Long, toId: Long) {
        mutate { list ->
            val from = list.indexOfFirst { it.id == fromId }
            val to = list.indexOfFirst { it.id == toId }
            if (from < 0 || to < 0) list
            else list.toMutableList().apply { add(to, removeAt(from)) }
        }
    }

    fun moveToTab(todo: Todo, tab: Tab) {
        mutate { list ->
            val current = list.find { it.id == todo.id } ?: return@mutate list
            if (current.tab == tab) return@mutate list
            listOf(current.copy(later = tab == Tab.LATER, repeat = tab == Tab.DAILY)) + (list - current)
        }
    }

    fun remove(id: Long): Pair<Todo, Int>? {
        val index = _items.value.indexOfFirst { it.id == id }
        val todo = _items.value.getOrNull(index) ?: return null
        val tomorrow = LocalDate.now().plusDays(1).toString()
        mutate { list ->
            if (todo.repeat) list.map { if (it.id == id) it.copy(hiddenUntil = tomorrow) else it }
            else list.filter { it.id != id }
        }
        changeStats(+1)
        return todo to index
    }

    fun restore(todo: Todo, index: Int) {
        val current = _items.value.find { it.id == todo.id }
        if (current != null && current.visibleOn(today())) return
        changeStats(-1)
        mutate { list ->
            list.filter { it.id != todo.id }.toMutableList().apply { add(index.coerceIn(0, size), todo) }
        }
    }

    private fun pickColor(list: List<Todo>): Int {
        val used = list.map { it.color }.toSet()
        val unused = Palette.indices.filter { it !in used }
        val recent = list.takeLast(Palette.size / 2).map { it.color }.toSet()
        val choices = unused.ifEmpty { Palette.indices.filter { it !in recent } }
        return choices.random()
    }

    private fun mutate(change: (List<Todo>) -> List<Todo>) {
        _items.update(change)
        val snapshot = _items.value
        viewModelScope.launch(Dispatchers.IO) { save(snapshot) }
    }

    private fun today() = LocalDate.now().toString()

    private fun changeStats(delta: Int) {
        _stats.update { st ->
            st.forToday(today()).let {
                it.copy(total = maxOf(0, it.total + delta), today = maxOf(0, it.today + delta))
            }
        }
        val snapshot = _stats.value
        viewModelScope.launch(Dispatchers.IO) { saveStats(snapshot) }
    }

    private fun loadStats(): Stats = runCatching {
        val o = JSONObject(statsFile.readText())
        Stats(o.optInt("total"), o.optString("day"), o.optInt("today"))
    }.getOrDefault(Stats())

    @Synchronized
    private fun saveStats(st: Stats) {
        val tmp = File(statsFile.parentFile, "stats.json.tmp")
        tmp.writeText(JSONObject().put("total", st.total).put("day", st.day).put("today", st.today).toString())
        tmp.renameTo(statsFile)
    }

    private fun load(): List<Todo> = runCatching {
        val arr = JSONArray(file.readText())
        (0 until arr.length()).fold(emptyList<Todo>()) { list, i ->
            val o = arr.getJSONObject(i)
            val color = o.optInt("color", -1).takeIf { it in Palette.indices } ?: pickColor(list)
            list + Todo(
                o.getLong("id"), o.getString("text"), color,
                o.optBoolean("later"), o.optBoolean("repeat"), o.optString("hiddenUntil"),
            )
        }
    }.getOrDefault(emptyList())

    @Synchronized
    private fun save(list: List<Todo>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("text", it.text).put("color", it.color).put("later", it.later)
                .put("repeat", it.repeat).put("hiddenUntil", it.hiddenUntil)) }
        val tmp = File(file.parentFile, "todos.json.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(file)
    }
}
