const EXPORT_FORMAT = 'fundpilot-export';
const SUPPORTED_FORMAT_VERSION = 1;

/**
 * 兼容裸迁移包和带 ApiResponse 外壳（`{data: ...}`）的文件。
 * 只校验顶层格式与版本，业务引用完整性由后端导入事务校验。
 */
export function normalizeImportBundle(raw) {
    const bundle = raw?.data && typeof raw.data === 'object' ? raw.data : raw;
    if (!bundle || typeof bundle !== 'object'
        || bundle.format !== EXPORT_FORMAT
        || bundle.formatVersion !== SUPPORTED_FORMAT_VERSION
        || !Array.isArray(bundle.users)) {
        throw new Error('不是有效的 FundPilot 迁移包（format/formatVersion/users 不匹配）');
    }
    return bundle;
}

export async function parseImportFile(file) {
    let text;
    try {
        text = await file.text();
    } catch {
        throw new Error('无法读取所选文件');
    }
    let raw;
    try {
        raw = JSON.parse(text);
    } catch {
        throw new Error('文件不是合法的 JSON');
    }
    return normalizeImportBundle(raw);
}
