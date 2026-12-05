import {afterEach, describe, expect, it, vi} from 'vitest';
import {downloadJson} from './download.js';

describe('downloadJson', () => {
    afterEach(() => {
        document.body.innerHTML = '';
        vi.restoreAllMocks();
    });

    it('把 JSON 写入 Blob 并触发带文件名的下载', () => {
        const createObjectURL = vi.fn(() => 'blob:fundpilot-export');
        const revokeObjectURL = vi.fn();
        Object.assign(URL, {createObjectURL, revokeObjectURL});
        const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});

        downloadJson({users: [{username: 'alice'}]}, 'fundpilot-export.json');

        expect(createObjectURL).toHaveBeenCalledTimes(1);
        const blob = createObjectURL.mock.calls[0][0];
        expect(blob.type).toBe('application/json;charset=utf-8');
        expect(click).toHaveBeenCalledTimes(1);
        expect(revokeObjectURL).toHaveBeenCalledWith('blob:fundpilot-export');
        expect(document.querySelector('a')).toBeNull();
    });
});
