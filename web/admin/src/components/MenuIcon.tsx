import {
  ApartmentOutlined,
  AuditOutlined,
  DatabaseOutlined,
  DollarOutlined,
  FileSearchOutlined,
  FileTextOutlined,
  HomeOutlined,
  IdcardOutlined,
  LineChartOutlined,
  PhoneOutlined,
  ProfileOutlined,
  SafetyOutlined,
  SettingOutlined,
  SolutionOutlined,
  TeamOutlined,
  UserSwitchOutlined,
  WalletOutlined,
} from '@ant-design/icons';
import { ICON_OF } from '../config/menu';

const ICONS: Record<string, typeof HomeOutlined> = {
  ApartmentOutlined,
  AuditOutlined,
  DatabaseOutlined,
  DollarOutlined,
  FileSearchOutlined,
  FileTextOutlined,
  HomeOutlined,
  IdcardOutlined,
  LineChartOutlined,
  PhoneOutlined,
  ProfileOutlined,
  SafetyOutlined,
  SettingOutlined,
  SolutionOutlined,
  TeamOutlined,
  UserSwitchOutlined,
  WalletOutlined,
};

/** 菜单项的线性图标（只是装饰，读屏不读） */
export function MenuIcon({ menuKey }: { menuKey: string }) {
  const Icon = ICONS[ICON_OF[menuKey]];
  return Icon ? <Icon aria-hidden /> : null;
}
