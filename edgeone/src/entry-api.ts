import { handleEdgeOneApi } from './handler';
import type { EdgeOneContext } from './storage';

export async function onRequest(context: EdgeOneContext): Promise<Response> {
  return handleEdgeOneApi(context);
}

export default onRequest;
