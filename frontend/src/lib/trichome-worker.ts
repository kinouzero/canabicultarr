import { analyzeTrichomes } from './trichome-analysis';

self.onmessage = ({ data }: MessageEvent<{ image: ImageData; sequence: number }>) => {
 const analysis = analyzeTrichomes(data.image);
 self.postMessage({ analysis, sequence: data.sequence });
};
