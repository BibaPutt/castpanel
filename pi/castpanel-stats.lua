-- CastPanel debug stats overlay (owner request 2026-12-15): FPS in/out,
-- dropped frames, A/V offset, cache, hwdec — top-left, toggled by receiverd
-- via IPC bindings castpanel-stats-on / castpanel-stats-off during link
-- playback. Pure mpv lua API, no external deps.
-- NOTE: ASS tags use [[...]] long strings so backslashes stay literal.
local mp = require("mp")

local overlay = mp.create_osd_overlay("ass-events")
local enabled = false
local timer = nil
local last_t, last_drops = nil, nil

local function num(p)
    return mp.get_property_number(p)
end

local function fmt_av()
    local avsync = num("avsync")
    if avsync ~= nil then
        return avsync * 1000
    end
    local a, v = num("audio-pts"), num("video-pts")
    if a ~= nil and v ~= nil then
        return (a - v) * 1000
    end
    local t = num("time-pos")
    if a ~= nil and t ~= nil then
        return (a - t) * 1000
    end
    return nil
end

local function tick()
    local w = num("osd-width") or 1280
    local h = num("osd-height") or 720
    overlay.res_x, overlay.res_y = w, h

    local t = num("time-pos") or 0
    local dur = num("duration") or 0
    local drops = num("frame-drop-count") or 0
    local ddrops = num("decoder-frame-drop-count") or 0
    local fps_in = num("estimated-vf-fps") or num("container-fps") or 0

    local eff, drate = fps_in, 0
    if last_t == nil or t < last_t then
        last_t, last_drops = t, drops
    else
        local dt = t - last_t
        if dt >= 0.25 and dt < 2.0 then
            drate = math.max(0, (drops - last_drops) / dt)
            if drate > fps_in then drate = fps_in end
            eff = math.max(0, fps_in - drate)
            last_t, last_drops = t, drops
        end
    end

    local av = fmt_av()
    local av_s = av ~= nil and string.format("%+0.0f ms", av) or "n/a"
    local cache = num("demuxer-cache-duration")
    local cache_s = cache ~= nil and string.format("%.0fs", cache) or "-"
    local hwdec = mp.get_property("hwdec-current") or "-"
    local vp = mp.get_property_native("video-params") or {}
    local res = (vp.w or 0) .. "x" .. (vp.h or 0)

    local fs = math.max(14, math.floor(h * 0.022))
    local lines = {
        [[{\1c&HC8CDD2&}CASTPANEL{\1c&HFFFFFF&}]] .. string.format("  %s  pos %.1f / %.1f", res, t, dur),
        string.format("FPS in %.1f  shown ~%.1f  (drops %.1f/s)", fps_in, eff, drate),
        string.format("A/V offset %s   cache %s", av_s, cache_s),
        string.format("drops %d  decoder-drops %d  hwdec %s", drops, ddrops, hwdec),
    }
    local bw, bh = math.floor(w * 0.335), fs * 5
    local ass = [[{\an7\pos(10,10)\fs]] .. fs .. [[\c&HFFFFFF&}{\p1\1a&H80&\bord0\shad0}m 0 0 l ]]
        .. bw .. [[ 0 l ]] .. bw .. " " .. bh .. [[ l 0 ]] .. bh
        .. [[{\p0}{\an7\pos(20,14)\fs]] .. fs .. [[\c&HFFFFFF&}]]
        .. lines[1] .. [[\N]] .. lines[2] .. [[\N]] .. lines[3] .. [[\N]] .. lines[4]
    overlay.data = ass
    overlay:update()
end

local function enable()
    if enabled then return end
    enabled = true
    last_t, last_drops = nil, nil
    mp.msg.info("castpanel-stats ON")
    if timer then timer:kill() end
    timer = mp.add_periodic_timer(1.0, tick)
    timer:resume()
    tick()
end

local function disable()
    enabled = false
    if timer then timer:kill() end
    timer = nil
    overlay.data = ""
    overlay:update()
end

mp.add_key_binding(nil, "castpanel-stats-on", enable)
mp.add_key_binding(nil, "castpanel-stats-off", disable)
mp.register_event("shutdown", disable)

-- WH024 watch-mode overlay (separate from the stats box above, which is
-- unchanged): gradient buffering card on the FIRST load only, corner
-- spinner on steady-state stalls, corner quality notice. Driven by
-- receiverd script-messages on castpanel-stats:
--   watch-begin <1|0>   1 = cold start (full-screen bar allowed),
--                       0 = rung switch / resume (never full-screen)
--   watch-notice <text> corner notice (quality switch, resume, cap)
--   watch-end           session over -> clear everything
-- The card reimplements the pairing-screen language (dark gradient
-- card, centered bold title) in ASS bands; no copied assets/fonts.
local watch_ov = mp.create_osd_overlay("ass-events")
local watchMode, watchFirst, watchStarted = false, false, false
local noticeText, noticeUntil = "", 0
local idleTicks = 0
local watchLastAss = nil

local function watch_clear()
    watch_ov.data = ""
    watch_ov:update()
    watchLastAss = ""
end

-- mpv 0.40 renamed add_script_message -> register_script_message.
local add_msg = mp.register_script_message or mp.add_script_message

add_msg("watch-begin", function(first)
    watchMode = true
    watchFirst = (first == "1")
    watchStarted = false
    idleTicks = 0
    mp.msg.info("watch-begin first=" .. tostring(first))
end)

add_msg("watch-notice", function(t)
    noticeText = t or ""
    noticeUntil = mp.get_time() + 4
end)

add_msg("watch-end", function()
    watchMode = false
    watchFirst = false
    watchStarted = false
    noticeText = ""
    watch_clear()
end)

local function wrect(x1, y1, x2, y2, color, alpha)
    return [[{\an7\pos(]] .. x1 .. "," .. y1 .. [[\p1\1c&H]] .. color
        .. [[&\1a&H]] .. alpha .. [[&\bord0\shad0}m 0 0 l ]] .. (x2 - x1)
        .. [[ 0 l ]] .. (x2 - x1) .. " " .. (y2 - y1) .. [[ l 0 ]] .. (y2 - y1)
        .. [[{\p0}]]
end

local function watch_tick()
    if not watchMode then return end
    local w = num("osd-width") or 1280
    local h = num("osd-height") or 720
    watch_ov.res_x, watch_ov.res_y = w, h
    -- Safety: sitting on the idle screen means the session is over no
    -- matter what was signalled (loadfile gaps blip idle-active).
    if mp.get_property_bool("idle-active") then
        idleTicks = idleTicks + 1
        if idleTicks >= 8 then
            watchMode = false
            watch_clear()
            return
        end
    else
        idleTicks = 0
    end
    local pc = mp.get_property_bool("paused-for-cache")
    local cd = num("demuxer-cache-duration") or 0
    local secs = num("cache-secs") or 60
    if secs <= 0 then secs = 60 end
    if pc == false then watchStarted = true end
    local t = mp.get_time()
    local ass = ""
    if watchFirst and not watchStarted and pc then
        -- Full-screen buffering card: FIRST load only, during the
        -- opening cache-pause hold. % = ahead / cache window.
        local cw, ch = math.floor(w * 0.46), math.floor(h * 0.30)
        local x1, y1 = math.floor((w - cw) / 2), math.floor((h - ch) / 2)
        for i = 0, 9 do
            local yy1 = y1 + math.floor(ch * i / 10)
            local yy2 = y1 + math.floor(ch * (i + 1) / 10)
            local a = string.format("%02X", 38 + i * 9)
            ass = ass .. wrect(x1, yy1, x1 + cw, yy2, "0B141D", a)
        end
        local pct = math.max(0, math.min(100, math.floor(cd / secs * 100)))
        local fs = math.max(30, math.floor(h * 0.055))
        ass = ass .. [[{\an8\pos(]] .. math.floor(w / 2) .. ","
            .. (y1 + math.floor(ch * 0.28)) .. [[\fs]] .. fs
            .. [[\b1\c&HFFFFFF&\bord0\shad0}Buffering]]
        local bw = math.floor(cw * 0.70)
        local bx = math.floor((w - bw) / 2)
        local by = y1 + math.floor(ch * 0.58)
        local bh = math.max(10, math.floor(h * 0.018))
        ass = ass .. wrect(bx, by, bx + bw, by + bh, "FFFFFF", "59")
        local fw = math.floor(bw * pct / 100)
        if fw > 0 then ass = ass .. wrect(bx, by, bx + fw, by + bh, "18B7D8", "00") end
        ass = ass .. [[{\an8\pos(]] .. math.floor(w / 2) .. "," .. (by + bh + 8)
            .. [[\fs]] .. math.max(16, math.floor(h * 0.030))
            .. [[\c&HC8CDD2&\bord0\shad0}]] .. pct .. [[%]]
    elseif pc and watchStarted then
        -- Steady-state stall: corner chip only; the last frame stays.
        local dots = ({ ".", "..", "...", "" })[math.floor(t * 2) % 4 + 1]
        local label = "Buffering" .. dots
        local fs = math.max(15, math.floor(h * 0.026))
        local bw2 = math.floor(fs * (10 + #label) * 0.62)
        local bx = w - bw2 - 16
        local by = h - math.floor(fs * 2.2) - 16
        ass = ass .. wrect(bx, by, bx + bw2, by + math.floor(fs * 2.2), "000000", "8C")
        ass = ass .. [[{\an8\pos(]] .. (bx + math.floor(bw2 / 2)) .. ","
            .. (by + 4) .. [[\fs]] .. fs
            .. [[\c&HFFFFFF&\bord0\shad0}]] .. label
    end
    -- Corner quality notice (top-right), ~4 s.
    if noticeText ~= "" and t < noticeUntil then
        local fs = math.max(15, math.floor(h * 0.026))
        local bw3 = math.floor(fs * (#noticeText + 2) * 0.60)
        local bx = w - bw3 - 16
        ass = ass .. wrect(bx, 16, bx + bw3, 16 + math.floor(fs * 2.0), "000000", "8C")
        ass = ass .. [[{\an8\pos(]] .. (bx + math.floor(bw3 / 2)) .. "," .. 20
            .. [[\fs]] .. fs .. [[\c&H18B7D8&\bord0\shad0}]] .. noticeText
    end
    if ass ~= watchLastAss then
        watchLastAss = ass
        watch_ov.data = ass
        watch_ov:update()
    end
end

mp.add_periodic_timer(0.5, watch_tick)
mp.register_event("shutdown", function()
    watchMode = false
    watch_clear()
end)
