/**
 * 要在运行时拿取值集或按名引用的后端枚举。
 * 后端枚举的类型以 types/<域>.ts 的联合类型为唯一登记处，只做类型比较的不进这里；
 * 纯前端概念（主题、语言、上传状态等）由各自的 composable 定义类型。
 */

/**
 * 设备状态
 * 真源 DeviceBO.java 的 DEVICE_STATE_* 与 V1__init.sql sys_device.state enum('0','1','2')，为字符串
 */
export enum DeviceState {
  OFFLINE = '0',  // 离线
  ONLINE = '1',   // 在线
  STANDBY = '2',  // 待机
}
