#!/bin/bash
# 文档归档脚本 - 清理过时的进度文档
# 创建日期: 2026-07-05

set -e

PROJECT_ROOT="C:/Users/Z13/Projects/freeway-agent"
ARCHIVE_DIR="$PROJECT_ROOT/archive/progress"

echo "📦 Freeway-Agent 文档归档工具"
echo "================================"
echo ""

# 创建归档目录
echo "创建归档目录..."
mkdir -p "$ARCHIVE_DIR"

# 待归档的文档列表
ARCHIVE_FILES=(
    # 重复的Phase 1报告
    "PHASE1_COMPLETE.md"
    "PHASE1_PROGRESS.md"
    "PHASE1_SUMMARY.md"
    "PHASE1_PROGRESS_2026-07-05.md"
    "PHASE1_FINAL_REPORT.md"

    # 重复的总结报告
    "TODAY_SUMMARY.md"
    "TODAY_COMPLETE_REPORT.md"
    "TODAY_FINAL_SUMMARY.md"
    "TODAY_SUMMARY_2026-07-05.md"
    "FINAL_SUMMARY.md"
    "FINAL_SUMMARY_2026-07-05.md"
    "FINAL_DAY_SUMMARY.md"
    "EPIC_DAY_SUMMARY.md"
    "ULTIMATE_SUMMARY.md"
    "DAY_COMPLETE.md"
    "ABC_COMPLETE.md"
    "ARCHITECTURE_COMPLETE.md"

    # 过时的进度文档
    "FIX_PROGRESS.md"
    "COMPILE_FIX_PLAN.md"
    "VERIFY_RESULT.md"
    "WORK_REPORT_2026-07-05.md"
    "STARTUP_TEST.md"

    # Phase 2/3启动文档
    "PHASE2_START.md"
    "PHASE2_REPORT.md"
    "PHASE3_START.md"
    "PHASE3_CONTEXT_COMPLETE.md"
    "PHASE3_TOOLS_COMPLETE.md"
)

# 执行归档
ARCHIVED_COUNT=0
SKIPPED_COUNT=0

for file in "${ARCHIVE_FILES[@]}"; do
    if [ -f "$PROJECT_ROOT/$file" ]; then
        echo "  📦 归档: $file"
        mv "$PROJECT_ROOT/$file" "$ARCHIVE_DIR/"
        ((ARCHIVED_COUNT++))
    else
        echo "  ⏭️  跳过: $file (不存在)"
        ((SKIPPED_COUNT++))
    fi
done

echo ""
echo "================================"
echo "✅ 归档完成！"
echo "   已归档: $ARCHIVED_COUNT 个文件"
echo "   已跳过: $SKIPPED_COUNT 个文件"
echo "   归档位置: $ARCHIVE_DIR"
echo ""
echo "📋 保留的核心文档:"
echo "   - CLAUDE.md (架构)"
echo "   - DEVELOPMENT_BASELINE.md (开发基准)"
echo "   - FOUNDATION_PLAN.md (原始规划)"
echo "   - PHASE1_COMPLETE_FINAL.md"
echo "   - PHASE2_COMPLETE.md"
echo "   - PHASE3_COMPLETE.md"
echo "   - PHASE_ALIGNMENT_AND_AUTOTRADING.md"
echo "   - TASK6-14_COMPLETE.md"
echo "   - EXCEPTION_AUDIT_SUMMARY.md"
echo ""
echo "🚀 项目现在更清晰了！可以开始Phase 4开发。"
