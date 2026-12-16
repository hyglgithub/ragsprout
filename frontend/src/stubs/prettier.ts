const unsupported = async (): Promise<never> => {
  throw new Error('Code pretty-print is not enabled in this build')
}

// eslint-disable-next-line import/no-default-export
export default { format: unsupported }
