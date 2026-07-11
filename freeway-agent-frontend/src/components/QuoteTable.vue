<template>
  <NDataTable
    :columns="columns"
    :data="quotes"
    :pagination="false"
    :bordered="false"
    size="small"
    striped
    class="quote-table"
    :row-class-name="getRowClassName"
    @update:sorter="handleSorterChange"
  />
</template>

<script setup lang="ts">
import { NDataTable } from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'

interface Quote {
  code: string
  name: string
  price: number
  change: number
  changePercent: number
  volume: number
  turnover: number
  [key: string]: any
}

interface Props {
  quotes: Quote[]
  columns: DataTableColumns<Quote>
}

defineProps<Props>()

const emit = defineEmits<{
  'sorter-change': [sorter: any]
}>()

const getRowClassName = (row: Quote) => {
  if (row.changePercent > 0) return 'row-up'
  if (row.changePercent < 0) return 'row-down'
  return ''
}

const handleSorterChange = (sorter: any) => {
  emit('sorter-change', sorter)
}
</script>

<style scoped>
.quote-table {
  font-size: 13px;
}

:deep(.row-up) {
  background-color: rgba(255, 69, 58, 0.03) !important;
}

:deep(.row-down) {
  background-color: rgba(52, 199, 89, 0.03) !important;
}

:deep(.n-data-table-th) {
  font-weight: 600;
  background: rgba(0, 0, 0, 0.02);
}
</style>
