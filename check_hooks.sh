#!/bin/bash
# 逐个核对 hook 目标：类存在 + 方法存在
# 用法：在反编译后的 smali 目录运行，或用第一个参数指定
SMALI_DIR="${1:-./smali}"
cd "$SMALI_DIR"

check() {
  local cls="$1"; local mtd="$2"; local label="$3"
  local f=$(find . -path "*/$cls.smali" 2>/dev/null | head -1)
  if [ -z "$f" ]; then
    printf "  [缺失类] %-28s %s\n" "$label" "$cls"
    return
  fi
  # 方法名在 .method 声明里出现（模糊匹配，含 -nBX6wN0 这类后缀）
  local n=$(grep -c "^\.method.* $mtd" "$f" 2>/dev/null || echo 0)
  if [ "$n" -gt 0 ]; then
    printf "  [OK]     %-28s %d 个匹配\n" "$label" "$n"
  else
    # 再模糊找前缀
    local n2=$(grep -c "^\.method.*${mtd}" "$f" 2>/dev/null || echo 0)
    if [ "$n2" -gt 0 ]; then
      printf "  [部分]   %-28s %d 个模糊匹配\n" "$label" "$n2"
    else
      printf "  [无方法] %-28s %s\n" "$label" "$mtd"
    fi
  fi
}

echo "=== 净化系列（HomeCleaner）==="
check "com/yy/myuko/shared/presentation/screen/main/me/MePageKt" "VipPromoCard" "hideMePromo"
check "com/yy/myuko/shared/presentation/screen/episode/widget/VipBannerKt" "NewVipBanner" "hideEpisodePromo"
check "com/yy/myuko/shared/presentation/screen/welfare/WelfareContentKt" "" "hideWelfarePromo"

echo ""
echo "=== 任务 Tab ==="
check "com/yy/myuko/shared/presentation/screen/main/MainPage" "getEntries" "taskTab"

echo ""
echo "=== 更新检查 ==="
check "com/yy/myuko/business/hotplug/core/BaseApkUpgradeCoordinator" "" "update"

echo ""
echo "=== 启动页 ==="
check "com/yy/myuko/shared/presentation/screen/splash/SplashAction\$Enter" "" "splash(Enter)"
check "com/yy/myuko/shared/presentation/screen/splash/SplashState\$Finished" "" "splash(Finished)"
