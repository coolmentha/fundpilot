import {describe, expect, it} from 'vitest';
import {normalizeImportBundle, parseImportFile} from './importBundle.js';

const bundle = {format: 'fundpilot-export', formatVersion: 1, users: []};

describe('importBundle', () => {
    it('接受裸迁移包和 ApiResponse 外壳', () => {
        expect(normalizeImportBundle(bundle)).toBe(bundle);
        expect(normalizeImportBundle({data: bundle})).toBe(bundle);
    });

    it('拒绝格式或版本不匹配的内容', () => {
        expect(() => normalizeImportBundle({format: 'other', formatVersion: 1, users: []}))
            .toThrow('不是有效的 FundPilot 迁移包');
        expect(() => normalizeImportBundle({format: 'fundpilot-export', formatVersion: 2, users: []}))
            .toThrow('不是有效的 FundPilot 迁移包');
        expect(() => normalizeImportBundle({format: 'fundpilot-export', formatVersion: 1}))
            .toThrow('不是有效的 FundPilot 迁移包');
    });

    it('解析文件文本', async () => {
        const file = {text: async () => JSON.stringify({data: bundle})};
        await expect(parseImportFile(file)).resolves.toStrictEqual(bundle);
    });

    it('对非法 JSON 给出可读错误', async () => {
        const file = {text: async () => '{bad json'};
        await expect(parseImportFile(file)).rejects.toThrow('文件不是合法的 JSON');
    });
});
