import fs from 'node:fs';
import path from 'node:path';
import { JOURNEYS_ROOT, type ShowcaseId } from './config.js';

export interface CustomizationOptionFixture {
  name: string;
  price: string;
  isDefault?: boolean;
  allergens: string[];
}

export interface CustomizationFixture {
  name: string;
  type: 'radio' | 'checkbox' | 'quantity';
  options: CustomizationOptionFixture[];
}

export interface ProductFixture {
  name: string;
  price: string;
  vat: string;
  description: string;
  allergens: string[];
  customizations: string[];
  markUnavailable?: boolean;
}

export interface CategoryFixture {
  name: string;
  description: string;
  icon: string;
  products: ProductFixture[];
}

export interface TableFixture {
  name: string;
  seats: number;
}

export interface ShowcaseFixture {
  id: ShowcaseId;
  tradeName: string;
  legalName: string;
  theme: string;
  addressLine: string;
  postalCode: string;
  city: string;
  province: string;
  phone: string;
  seriesPrefix: string;
  defaultVatRate: string;
  service: {
    dineIn: boolean;
    takeaway: boolean;
    tableQrTrusted: boolean;
  };
  customizations: CustomizationFixture[];
  categories: CategoryFixture[];
  tables: TableFixture[];
  staff: {
    withoutEmail: { fullName: string; usernamePrefix: string; role: string };
    withEmail: { fullName: string; usernamePrefix: string; role: string };
  };
  businessCustomer: {
    name: string;
    taxId: string;
    country: string;
    address: string;
  };
  foreignVatCustomer: {
    name: string;
    taxId: string;
    country: string;
    idType: string;
    address: string;
  };
}

export function loadShowcaseFixture(id: ShowcaseId): ShowcaseFixture {
  const file = path.join(JOURNEYS_ROOT, 'fixtures', `${id}.json`);
  return JSON.parse(fs.readFileSync(file, 'utf8')) as ShowcaseFixture;
}
