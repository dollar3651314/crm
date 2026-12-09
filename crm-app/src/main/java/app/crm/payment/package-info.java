/**
 * payment 模块（技术方案 1.4）。别的模块只能调本模块 {@code api} 包里的类（ModuleBoundaryTest 检查）。
 * 替身（{@code fake} 包）在测试代码里，不进生产 jar；真实实现按开发计划的批次加。
 */
package app.crm.payment;
