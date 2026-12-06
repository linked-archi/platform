export { default as ReportView } from './ReportView.vue';
export { renderReportHtml } from './export';
export { renderReportImage, rasterizeReportImage, type ReportImageSource } from './image-export';
export { default as DashboardView } from './DashboardView.vue';
export const reportViewModule = { id: 'section-report', title: 'Section report', schemaVersion: 1 } as const;
