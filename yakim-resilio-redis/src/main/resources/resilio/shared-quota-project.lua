-- 权威配置投影：只允许 epoch 单调递增写入，SDK 不能用旧快照覆盖新配置。
-- KEYS[1] = 配置键
-- ARGV: 1 期望的旧 epoch（不存在时传 -1）, 2 新 epoch, 3 permits, 4 period(微秒), 5 burst, 6 算法标签
-- 返回：1 写入成功, -1 新 epoch 不大于现存（过期写入）, -2 期望旧 epoch 不匹配（并发写入）
local current = redis.call('HGET', KEYS[1], 'epoch')
local expected = tonumber(ARGV[1])
local nextEpoch = tonumber(ARGV[2])
if current then
  local currentEpoch = tonumber(current)
  if currentEpoch >= nextEpoch then
    return -1
  end
  if currentEpoch ~= expected then
    return -2
  end
elseif expected ~= -1 then
  return -2
end
redis.call('HSET', KEYS[1], 'epoch', ARGV[2], 'permits', ARGV[3], 'period', ARGV[4],
    'burst', ARGV[5], 'tag', ARGV[6])
return 1
