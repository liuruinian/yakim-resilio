-- 共享配额准入：单次 EVAL 内完成「读权威配置 + 取 Redis 时间 + GCRA 判定 + 写债务」。
-- KEYS[1] = 配置键, KEYS[2] = 主体状态键（同一 hash tag，必然同 slot）
-- 返回单个字符串 "code:value" 而非数组：阻塞与响应式客户端对数组结果的映射语义不同，
-- 统一成一条 bulk string 可避免两侧解析分叉。
--   1:<epoch>      -> 放行，值为生效的配置 epoch
--   0:<waitMicros> -> 额度不足，值为还需等待的微秒数
--  -1:0           -> 权威配置缺失（未投影或已删除）
--  -2:0           -> 状态由另一种算法写入，必须迁移，禁止混算
local cfg = redis.call('HMGET', KEYS[1], 'epoch', 'permits', 'period', 'burst', 'tag')
if not cfg[1] then
  return '-1:0'
end
local epoch = tonumber(cfg[1])
local permits = tonumber(cfg[2])
local period = tonumber(cfg[3])
local burst = tonumber(cfg[4])
local tag = cfg[5]
if not permits or not period or not burst or permits <= 0 or period <= 0 or burst <= 0 then
  return '-1:0'
end

-- 一律使用 Redis 服务端时间：多 Pod 的墙钟偏差会直接破坏共享语义。
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000000 + tonumber(t[2])

local state = redis.call('HMGET', KEYS[2], 'tat', 'tag')
if state[2] and state[2] ~= tag then
  return '-2:0'
end
local tat = tonumber(state[1])
if not tat then
  tat = now
end

local step = math.ceil(period / permits)
local tolerance = (burst - 1) * step

local debt = tat - now
if debt > tolerance then
  return '0:' .. string.format('%.0f', math.ceil(debt - tolerance))
end

local nextTat = tat
if nextTat < now then
  nextTat = now
end
nextTat = nextTat + step
-- 必须用 %.0f 而非 tostring：Lua 5.1 的 tostring 只保留 14 位有效数字，
-- 微秒级 TAT 会被写成 1.7963e+15 而丢掉末位精度。
redis.call('HSET', KEYS[2], 'tat', string.format('%.0f', nextTat), 'tag', tag)
-- TTL 必须覆盖剩余债务与容忍窗口，否则过早过期会让主体重新拿满突发额度。
redis.call('PEXPIRE', KEYS[2], math.ceil((nextTat - now + tolerance) / 1000) + 60000)
return '1:' .. string.format('%.0f', epoch)
